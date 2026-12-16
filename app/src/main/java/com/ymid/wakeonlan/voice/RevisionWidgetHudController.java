package com.ymid.wakeonlan.voice;

import android.accessibilityservice.AccessibilityService;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;

import com.ymid.wakeonlan.RevisionWidgetRuntimeService;

import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ServerHandshake;
import org.json.JSONObject;

import java.net.URI;

/**
 * Minimal RE:Vision-owned HUD. Its socket, reconnect callback and overlay exist
 * only while unified RE:Widget mode is ON.
 */
final class RevisionWidgetHudController {
    private static final String TAG = "RevisionWidgetHUD";
    private static final String WS_URL =
            "ws://127.0.0.1:38765/?token=revision-lab-only&client=revision-widget-hud";

    private final AccessibilityService service;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final BroadcastReceiver modeReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (!RevisionWidgetRuntimeService.ACTION_WIDGET_MODE_CHANGED.equals(
                    intent == null ? null : intent.getAction())) return;
            widgetModeEnabled = intent.getBooleanExtra(
                    RevisionWidgetRuntimeService.EXTRA_WIDGET_MODE_ENABLED, false);
            if (widgetModeEnabled) startHud(); else stopHud();
        }
    };

    private WindowManager windowManager;
    private TextView hudText;
    private WebSocketClient socket;
    private boolean receiverRegistered;
    private volatile boolean active;
    private volatile boolean widgetModeEnabled;
    private volatile boolean homeVisible;
    private boolean connecting;
    private long reconnectDelayMs = 3000L;
    private String wifiLabel = "Wi-Fi: …";
    private String foregroundPackage = "";
    private String foregroundClass = "";
    private static final int MAX_DRAWER_SCAN_NODES = 500;
    private static final long HOME_STATE_DEBOUNCE_MS = 450L;
    private final Runnable homeStateCheck = this::applyStableHomeState;

    RevisionWidgetHudController(AccessibilityService service) {
        this.service = service;
    }

    void register() {
        if (!receiverRegistered) {
            IntentFilter filter = new IntentFilter(
                    RevisionWidgetRuntimeService.ACTION_WIDGET_MODE_CHANGED);
            if (Build.VERSION.SDK_INT >= 33) {
                service.registerReceiver(modeReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                service.registerReceiver(modeReceiver, filter);
            }
            receiverRegistered = true;
        }
        widgetModeEnabled = service.getSharedPreferences(
                "revision_widget_mode", Context.MODE_PRIVATE).getBoolean("enabled", false);
        AccessibilityNodeInfo root = getForegroundApplicationRoot();
        if (root != null) {
            CharSequence pkg = root.getPackageName();
            CharSequence cls = root.getClassName();
            foregroundPackage = pkg == null ? "" : pkg.toString();
            foregroundClass = cls == null ? "" : cls.toString();
        }
        homeVisible = isHomeScreen(root);
        Log.i(TAG, "Initial foreground package=" + foregroundPackage
                + ", rootClass=" + (root == null ? "" : root.getClassName())
                + ", homeVisible=" + homeVisible);
        if (widgetModeEnabled && homeVisible) startHud(); else stopHud();
    }

    void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;

        // Classify the visible screen only from the active-window root. Event package
        // and class values can belong to transient system/animation windows and must
        // never by themselves switch the HUD off while Rokid Launcher is still active.
        AccessibilityNodeInfo root = getForegroundApplicationRoot();
        if (root != null && root.getPackageName() != null) {
            String rootPackage = root.getPackageName().toString();
            if (!rootPackage.isEmpty()) {
                if (!rootPackage.equals(foregroundPackage)) {
                    foregroundPackage = rootPackage;
                    foregroundClass = "";
                }
                CharSequence rootClass = root.getClassName();
                foregroundClass = rootClass == null ? "" : rootClass.toString();
            }
        }

        // A missing/empty root is inconclusive. The debounced check will also defer
        // rather than interpreting an intermediate null window as leaving the launcher.
        handler.removeCallbacks(homeStateCheck);
        handler.postDelayed(homeStateCheck, HOME_STATE_DEBOUNCE_MS);
    }

    private void applyStableHomeState() {
        AccessibilityNodeInfo root = getForegroundApplicationRoot();
        if (root != null) {
            CharSequence rootPkg = root.getPackageName();
            String activePackage = rootPkg == null ? "" : rootPkg.toString();
            if (!activePackage.isEmpty()
                    && !activePackage.equals(foregroundPackage)) {
                foregroundPackage = activePackage;
                foregroundClass = "";
            }
        } else {
            // Never keep the HUD over an unknown or non-application foreground.
            // A stale Launcher classification is worse than briefly hiding it
            // during a transition; the next application-window event will restore it.
            foregroundPackage = "";
            foregroundClass = "";
            if (homeVisible) {
                homeVisible = false;
                Log.i(TAG, "HUD hidden: no active application window could be confirmed");
            }
            stopHud();
            return;
        }

        boolean onHome = isHomeScreen(root);
        if (onHome == homeVisible) return;

        homeVisible = onHome;
        Log.i(TAG, "Stable HUD foreground changed: package=" + foregroundPackage
                + ", activity=" + foregroundClass
                + ", rootClass=" + (root == null ? "" : root.getClassName())
                + ", allApps=" + isAllAppsDrawer(root)
                + ", homeVisible=" + homeVisible);
        if (homeVisible && widgetModeEnabled) startHud();
        else stopHud();
    }

    /**
     * Read the foreground application window, not an arbitrary active root.
     * Accessibility overlays and system windows must not keep a stale Launcher
     * package classified as foreground.
     */
    private AccessibilityNodeInfo getForegroundApplicationRoot() {
        try {
            java.util.List<AccessibilityWindowInfo> windows = service.getWindows();
            if (windows != null) {
                AccessibilityNodeInfo focusedRoot = null;
                for (AccessibilityWindowInfo window : windows) {
                    if (window == null
                            || window.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                    AccessibilityNodeInfo candidate = window.getRoot();
                    if (candidate == null || candidate.getPackageName() == null) continue;
                    if (window.isActive()) return candidate;
                    if (window.isFocused() && focusedRoot == null) focusedRoot = candidate;
                }
                if (focusedRoot != null) return focusedRoot;
            }
        } catch (RuntimeException failure) {
            Log.w(TAG, "Unable to inspect application windows", failure);
        }
        return null;
    }

    private boolean isHomeScreen(AccessibilityNodeInfo root) {
        // The Launcher package hosts both the home screen and the all-apps drawer
        // in the same Activity. Package equality alone therefore leaves the HUD
        // visible over the app drawer. Keep it only on the actual home surface.
        if (!"com.rokid.os.sprite.launcher".equals(foregroundPackage)) return false;
        return root != null && !isAllAppsDrawer(root);
    }

    private boolean isAllAppsDrawer(AccessibilityNodeInfo root) {
        if (root == null) return false;
        java.util.ArrayDeque<AccessibilityNodeInfo> pending = new java.util.ArrayDeque<>();
        pending.add(root);
        int scanned = 0;
        while (!pending.isEmpty() && scanned++ < MAX_DRAWER_SCAN_NODES) {
            AccessibilityNodeInfo node = pending.removeFirst();
            String cls = node.getClassName() == null ? "" : node.getClassName().toString();
            String text = node.getText() == null ? "" : node.getText().toString();
            String description = node.getContentDescription() == null
                    ? "" : node.getContentDescription().toString();
            String combined = (cls + " " + text + " " + description)
                    .toLowerCase(java.util.Locale.ROOT);
            if (combined.contains("allapps")
                    || combined.contains("appdrawer")
                    || combined.contains("all applications")
                    || combined.contains("all apps")
                    || combined.contains("все приложения")
                    || combined.contains("меню приложений")) return true;
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) pending.addLast(child);
            }
        }
        return false;
    }

    private void startHud() {
        // Re-check the real foreground application at every start request.
        // Broadcast/WebSocket mode updates must not resurrect the overlay using
        // a stale "Home was visible" value from an earlier screen.
        AccessibilityNodeInfo foregroundRoot = getForegroundApplicationRoot();
        if (foregroundRoot == null) {
            foregroundPackage = "";
            foregroundClass = "";
            homeVisible = false;
        } else {
            CharSequence pkg = foregroundRoot.getPackageName();
            CharSequence cls = foregroundRoot.getClassName();
            foregroundPackage = pkg == null ? "" : pkg.toString();
            foregroundClass = cls == null ? "" : cls.toString();
            homeVisible = isHomeScreen(foregroundRoot);
        }
        if (!widgetModeEnabled || !homeVisible || active) return;
        active = true;
        wifiLabel = "Wi-Fi: …";
        if (!createHudView()) {
            active = false;
            return;
        }
        render();
        connect();
        Log.i(TAG, "HUD started with RE:Widget mode");
    }

    private boolean createHudView() {
        if (hudText != null) return true;
        windowManager = (WindowManager) service.getSystemService(Context.WINDOW_SERVICE);
        if (windowManager == null) return false;

        TextView text = new TextView(service);
        text.setSingleLine(true);
        text.setEllipsize(TextUtils.TruncateAt.END);
        text.setTextSize(10.5f);
        text.setTextColor(Color.argb(205, 190, 199, 190));
        text.setTypeface(android.graphics.Typeface.create(
                "sans-serif-medium", android.graphics.Typeface.NORMAL));
        text.setGravity(Gravity.CENTER);
        text.setPadding(dp(3), dp(1), dp(3), dp(1));
        text.setBackgroundColor(Color.TRANSPARENT);

        int width = Math.max(dp(160),
                Math.round(service.getResources().getDisplayMetrics().widthPixels * 0.92f));
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                width, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        params.y = dp(8);
        try {
            windowManager.addView(text, params);
            hudText = text;
            return true;
        } catch (RuntimeException failure) {
            Log.e(TAG, "Unable to attach HUD overlay", failure);
            windowManager = null;
            return false;
        }
    }

    private int dp(float value) {
        return Math.round(value * service.getResources().getDisplayMetrics().density);
    }

    private void render() {
        if (!active || hudText == null) return;
        String voice = VoiceBridgeAccessibilityService.isMainServerRunning()
                ? "RE:Voice ●" : "RE:Voice ○";
        hudText.setText(voice + "   RE:Widget ●   " + wifiLabel);
    }

    private void connect() {
        if (!active || connecting) return;
        WebSocketClient current = socket;
        if (current != null && current.isOpen()) return;
        connecting = true;
        try {
            final WebSocketClient client = new WebSocketClient(URI.create(WS_URL)) {
                @Override public void onOpen(ServerHandshake handshake) {
                    connecting = false;
                    if (!active || socket != this) {
                        close();
                        return;
                    }
                    reconnectDelayMs = 3000L;
                    try {
                        JSONObject request = new JSONObject();
                        request.put("type", "widget_subscribe");
                        request.put("topic", "wifi");
                        send(request.toString());
                    } catch (Exception failure) {
                        Log.w(TAG, "HUD Wi-Fi subscription failed", failure);
                    }
                }

                @Override public void onMessage(String message) {
                    if (!active) return;
                    try {
                        JSONObject envelope = new JSONObject(message);
                        String type = envelope.optString("type", "");
                        if ("widget_mode".equals(type)) {
                            boolean enabled = envelope.optBoolean("enabled", false);
                            handler.post(() -> {
                                if (enabled) startHud(); else stopHud();
                            });
                        } else if ("widget_data".equals(type)
                                && "wifi".equals(envelope.optString("topic", ""))) {
                            JSONObject payload = envelope.optJSONObject("payload");
                            if (payload != null) handler.post(() -> updateWifi(payload));
                        }
                    } catch (Exception failure) {
                        Log.w(TAG, "Invalid HUD message", failure);
                    }
                }

                @Override public void onClose(int code, String reason, boolean remote) {
                    connecting = false;
                    if (socket == this) socket = null;
                    scheduleReconnect();
                }

                @Override public void onError(Exception failure) {
                    connecting = false;
                    if (socket == this) socket = null;
                    Log.w(TAG, "HUD WebSocket error", failure);
                    scheduleReconnect();
                }
            };
            socket = client;
            client.connect();
        } catch (RuntimeException failure) {
            connecting = false;
            Log.w(TAG, "HUD WebSocket connect failed", failure);
            scheduleReconnect();
        }
    }

    private void updateWifi(JSONObject state) {
        if (!active) return;
        boolean enabled = state.optBoolean("enabled", false);
        boolean connected = state.optBoolean("connected", false);
        boolean ssidAvailable = state.optBoolean("ssidAvailable", false);
        String ssid = state.optString("ssid", "").trim();
        if (!enabled) wifiLabel = "Wi-Fi: OFF";
        else if (!connected) wifiLabel = "Wi-Fi: нет сети";
        else if (ssidAvailable && !ssid.isEmpty()
                && !"<unknown ssid>".equalsIgnoreCase(ssid)) wifiLabel = "Wi-Fi: " + ssid;
        else wifiLabel = "Wi-Fi: подключён";
        render();
    }

    private void scheduleReconnect() {
        if (!active) return;
        handler.removeCallbacks(reconnectRunnable);
        handler.postDelayed(reconnectRunnable, reconnectDelayMs);
        reconnectDelayMs = Math.min(15000L, reconnectDelayMs * 2L);
    }

    private final Runnable reconnectRunnable = this::connect;

    private void stopHud() {
        active = false;
        handler.removeCallbacks(reconnectRunnable);
        WebSocketClient current = socket;
        socket = null;
        connecting = false;
        if (current != null) {
            try { current.close(); } catch (RuntimeException failure) {
                Log.w(TAG, "HUD socket close failed", failure);
            }
        }
        if (windowManager != null && hudText != null) {
            try { windowManager.removeViewImmediate(hudText); }
            catch (RuntimeException failure) { Log.w(TAG, "HUD overlay removal failed", failure); }
        }
        hudText = null;
        windowManager = null;
        Log.i(TAG, "HUD stopped; overlay, socket and reconnect work released");
    }

    void close() {
        handler.removeCallbacks(homeStateCheck);
        stopHud();
        if (receiverRegistered) {
            try { service.unregisterReceiver(modeReceiver); }
            catch (RuntimeException ignored) { }
            receiverRegistered = false;
        }
    }
}

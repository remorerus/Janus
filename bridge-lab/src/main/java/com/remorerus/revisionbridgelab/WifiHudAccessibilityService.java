package com.remorerus.revisionbridgelab;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.Context;
import android.content.Intent;
import android.content.BroadcastReceiver;
import android.content.IntentFilter;
import android.net.Uri;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ServerHandshake;
import org.json.JSONObject;

import java.net.URI;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Visual Wi-Fi HUD. All displayed network state is supplied by Bridge Lab over its local WebSocket. */
public final class WifiHudAccessibilityService extends AccessibilityService {
    private static final String TAG = "RevisionBridgeLabWifiHUD";
    private final Handler handler = new Handler(Looper.getMainLooper());
    private WindowManager windowManager;
    private View panel;
    private TextView ssidText, statusText;
    private SignalView signalView;
    private LockView lockView;
    private volatile boolean serviceActive;
    private volatile boolean connecting;
    private volatile WebSocketClient wifiSocket;
    private long reconnectDelayMs = 3000L;
    private String homePackage, lastForegroundPackage;
    private BroadcastReceiver widgetModeReceiver;
    private final Runnable reconnect = this::connectToBridgeLab;
    private final Runnable visibilityRefresh = () -> {
        String foreground = lastForegroundPackage;
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root != null && root.getPackageName() != null) foreground = root.getPackageName().toString();
        updateVisibility(foreground);
    };
    @Override public void onServiceConnected() {
        super.onServiceConnected();
        widgetModeReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                boolean enabled = intent != null && intent.getBooleanExtra(
                        LocalBridgeService.EXTRA_WIDGET_MODE_ENABLED, false);
                if (enabled) startHud(); else stopHud();
            }
        };
        IntentFilter filter = new IntentFilter(LocalBridgeService.ACTION_WIDGET_MODE_CHANGED);
        registerReceiver(widgetModeReceiver, filter);
        if (isWidgetModeEnabled()) startHud();
        else stopHud();
    }

    private boolean isWidgetModeEnabled() {
        try {
            Bundle state = getContentResolver().call(
                    Uri.parse("content://com.ymid.wakeonlan.devicemirror/devices"),
                    "get_widget_monitoring", null, null);
            return state != null && state.getBoolean("ok", false)
                    && state.getBoolean("enabled", false);
        } catch (RuntimeException failure) {
            Log.w(TAG, "Cannot verify RE:Vision widget mode; keeping HUD OFF", failure);
            return false;
        }
    }

    private void startHud() {
        if (serviceActive) return;
        AccessibilityServiceInfo info = getServiceInfo();
        if (info != null) {
            info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                    | AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED;
            setServiceInfo(info);
        }
        serviceActive = true;
        resolveHomePackage();
        createHud();
        scheduleVisibility(null);
        connectToBridgeLab();
        Log.i(TAG, "Wi-Fi HUD active because unified widget mode is ON");
    }

    private void unregisterWidgetModeReceiver() {
        if (widgetModeReceiver == null) return;
        try { unregisterReceiver(widgetModeReceiver); } catch (RuntimeException ignored) { }
        widgetModeReceiver = null;
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        if (!serviceActive || event == null) return;
        int type = event.getEventType();
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                || type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
            scheduleVisibility(event.getPackageName());
    }
    @Override public void onInterrupt() { Log.w(TAG, "Accessibility events interrupted"); }
    @Override public boolean onUnbind(Intent intent) {
        unregisterWidgetModeReceiver();
        stopHud();
        return super.onUnbind(intent);
    }
    @Override public void onDestroy() {
        unregisterWidgetModeReceiver();
        stopHud();
        super.onDestroy();
    }

    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    private void resolveHomePackage() {
        homePackage = null;
        try {
            Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            android.content.pm.ResolveInfo info = getPackageManager().resolveActivity(
                    home, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY);
            if (info != null && info.activityInfo != null) homePackage = info.activityInfo.packageName;
        } catch (RuntimeException e) { Log.w(TAG, "Could not resolve HOME launcher", e); }
        Log.i(TAG, "HUD HOME package=" + homePackage);
    }

    private void createHud() {
        if (panel != null) return;
        windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        if (windowManager == null) return;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.HORIZONTAL);
        root.setGravity(Gravity.CENTER_VERTICAL);
        root.setPadding(dp(12), dp(7), dp(12), dp(7));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xD9001905);
        bg.setCornerRadius(dp(12));
        bg.setStroke(dp(2), Color.rgb(0, 255, 48));
        root.setBackground(bg);

        signalView = new SignalView(this);
        root.addView(signalView, new LinearLayout.LayoutParams(dp(36), dp(24)));
        LinearLayout labels = new LinearLayout(this);
        labels.setOrientation(LinearLayout.VERTICAL);
        labels.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, WindowManager.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = dp(9); lp.rightMargin = dp(7);
        root.addView(labels, lp);

        ssidText = new TextView(this);
        ssidText.setTextColor(Color.rgb(45,255,72));
        ssidText.setTextSize(16);
        ssidText.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        ssidText.setSingleLine(true);
        ssidText.setEllipsize(TextUtils.TruncateAt.END);
        labels.addView(ssidText);

        statusText = new TextView(this);
        statusText.setTextColor(Color.rgb(45,255,72));
        statusText.setTextSize(10);
        statusText.setSingleLine(true);
        statusText.setEllipsize(TextUtils.TruncateAt.END);
        labels.addView(statusText);

        lockView = new LockView(this);
        root.addView(lockView, new LinearLayout.LayoutParams(dp(22), dp(24)));

        int width = Math.round(getResources().getDisplayMetrics().widthPixels * 0.78f);
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                width, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        params.y = dp(12);
        try {
            windowManager.addView(root, params);
            panel = root;
            panel.setVisibility(View.GONE);
        } catch (RuntimeException e) {
            Log.e(TAG, "Could not attach Wi-Fi HUD", e);
            panel = null; windowManager = null; ssidText = null; statusText = null;
            signalView = null; lockView = null; return;
        }
    }

    private void scheduleVisibility(CharSequence packageName) {
        if (packageName != null && packageName.length() > 0) lastForegroundPackage = packageName.toString();
        handler.removeCallbacks(visibilityRefresh);
        handler.postDelayed(visibilityRefresh, 180L);
    }
    private void updateVisibility(String foreground) {
        if (panel == null) return;
        boolean show = homePackage != null && homePackage.equals(foreground);
        int target = show ? View.VISIBLE : View.GONE;
        if (panel.getVisibility() != target) {
            panel.setVisibility(target);
            Log.i(TAG, "HUD visible=" + show + ", foreground=" + foreground);
        }
    }

    private void connectToBridgeLab() {
        if (!serviceActive || connecting) return;
        WebSocketClient current = wifiSocket;
        if (current != null && current.isOpen()) return;
        connecting = true;
        try {
            final WebSocketClient client = new WebSocketClient(
                    URI.create("ws://127.0.0.1:38765/?token=revision-lab-only&client=runtime-wifi-hud")) {
                @Override public void onOpen(ServerHandshake handshake) {
                    connecting = false;
                    if (!serviceActive || wifiSocket != this) {
                        close();
                        return;
                    }
                    reconnectDelayMs = 3000L;
                    try {
                        JSONObject request = new JSONObject();
                        request.put("type", "widget_subscribe");
                        request.put("topic", "wifi");
                        send(request.toString());
                        Log.i(TAG, "Bridge Lab WebSocket connected; subscribed topic=wifi");
                    } catch (Exception e) {
                        Log.e(TAG, "Could not subscribe to Bridge Lab Wi-Fi topic", e);
                    }
                }
                @Override public void onMessage(String message) {
                    if (!serviceActive) return;
                    try {
                        JSONObject envelope = new JSONObject(message);
                        String type = envelope.optString("type", "");
                        if ("widget_data".equals(type) && "wifi".equals(envelope.optString("topic", ""))) {
                            JSONObject payload = envelope.optJSONObject("payload");
                            if (payload != null) handler.post(() -> updateHud(payload));
                        } else if ("widget_error".equals(type) && "wifi".equals(envelope.optString("topic", ""))) {
                            handler.post(() -> showBridgeUnavailable("Ошибка данных Bridge Lab"));
                        }
                    } catch (Exception e) {
                        Log.w(TAG, "Invalid Bridge Lab Wi-Fi message", e);
                    }
                }
                @Override public void onClose(int code, String reason, boolean remote) {
                    connecting = false;
                    if (wifiSocket == this) wifiSocket = null;
                    Log.w(TAG, "Bridge Lab WebSocket closed: " + code + " " + reason);
                    scheduleReconnect();
                }
                @Override public void onError(Exception error) {
                    connecting = false;
                    Log.w(TAG, "Bridge Lab WebSocket error", error);
                    if (wifiSocket == this) wifiSocket = null;
                    scheduleReconnect();
                }
            };
            wifiSocket = client;
            client.connect();
        } catch (Exception e) {
            connecting = false;
            Log.e(TAG, "Could not create Bridge Lab WebSocket client", e);
            scheduleReconnect();
        }
    }

    private void scheduleReconnect() {
        if (!serviceActive) return;
        handler.removeCallbacks(reconnect);
        handler.postDelayed(reconnect, reconnectDelayMs);
        reconnectDelayMs = Math.min(15000L, reconnectDelayMs * 2L);
        handler.post(() -> showBridgeUnavailable("Ожидание Bridge Lab…"));
    }

    private void updateHud(JSONObject state) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post(() -> updateHud(state));
            return;
        }
        if (panel == null || ssidText == null || statusText == null || state == null) return;
        boolean enabled = state.optBoolean("enabled", false);
        boolean connected = state.optBoolean("connected", false);
        boolean ssidAvailable = state.optBoolean("ssidAvailable", false);
        String ssid = state.optString("ssid", "");
        ssidText.setText(connected && ssidAvailable && !ssid.isEmpty() ? ssid : "Wi-Fi");
        statusText.setText(!enabled ? "Wi-Fi выключен"
                : !connected ? "Включён · нет подключения"
                : !ssidAvailable || ssid.isEmpty() ? "Подключено · имя сети недоступно" : "Подключено");
        int level = state.optInt("signalLevel", -1);
        signalView.setSignal(connected ? level : 0, connected && level >= 0);
        lockView.setSecured(connected && state.optBoolean("secured", false));
    }

    private void showBridgeUnavailable(String message) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post(() -> showBridgeUnavailable(message));
            return;
        }
        if (panel == null || ssidText == null || statusText == null) return;
        ssidText.setText("Bridge Lab");
        statusText.setText(message);
        signalView.setSignal(0, false);
        lockView.setSecured(false);
    }

    private void stopHud() {
        serviceActive = false;
        AccessibilityServiceInfo info = getServiceInfo();
        if (info != null) {
            info.eventTypes = 0;
            setServiceInfo(info);
        }
        handler.removeCallbacks(reconnect);
        handler.removeCallbacks(visibilityRefresh);
        lastForegroundPackage = null;
        WebSocketClient client = wifiSocket;
        wifiSocket = null;
        connecting = false;
        if (client != null) {
            try { client.close(); } catch (RuntimeException e) { Log.w(TAG, "Bridge Lab socket close failed", e); }
        }
        if (windowManager != null && panel != null) {
            try { windowManager.removeViewImmediate(panel); } catch (RuntimeException e) { Log.w(TAG, "HUD remove failed", e); }
        }
        panel = null; windowManager = null; ssidText = null; statusText = null; signalView = null; lockView = null;
    }

    private final class SignalView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int level; private boolean known;
        SignalView(Context c) { super(c); }
        void setSignal(int value, boolean isKnown) { level = Math.max(-1, Math.min(4, value)); known = isKnown; invalidate(); }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float bar=dp(3), gap=dp(1.5f), bottom=getHeight()-dp(2);
            for (int i=0;i<4;i++) {
                float h=dp(5+i*4), left=dp(1)+i*(bar+gap);
                paint.setColor(known && level>=0 && i<=level ? Color.rgb(45,255,72) : 0x5545FF48);
                paint.setStyle(Paint.Style.FILL);
                canvas.drawRoundRect(left,bottom-h,left+bar,bottom,dp(1),dp(1),paint);
            }
            paint.setColor(Color.rgb(45,255,72)); paint.setTextSize(dp(10));
            paint.setTypeface(Typeface.DEFAULT_BOLD); paint.setStyle(Paint.Style.FILL);
            canvas.drawText(known && level>=0 ? String.valueOf(level+1) : "–",dp(23),dp(15),paint);
        }
    }
    private final class LockView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG); private boolean secured;
        LockView(Context c) { super(c); }
        void setSecured(boolean value) { secured=value; invalidate(); }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas); if (!secured) return;
            float cx=getWidth()/2f, top=dp(4), bodyTop=dp(12), bodyBottom=dp(21);
            paint.setColor(Color.rgb(45,255,72)); paint.setStrokeWidth(dp(1.6f));
            paint.setStrokeCap(Paint.Cap.ROUND); paint.setStyle(Paint.Style.STROKE);
            canvas.drawArc(new RectF(cx-dp(5),top,cx+dp(5),bodyTop+dp(2)),180,-180,false,paint);
            paint.setStyle(Paint.Style.FILL);
            canvas.drawRoundRect(new RectF(cx-dp(7),bodyTop,cx+dp(7),bodyBottom),dp(2),dp(2),paint);
            paint.setColor(0xFF003B0A); canvas.drawCircle(cx,bodyTop+dp(4),dp(1.3f),paint);
            canvas.drawRect(cx-dp(0.8f),bodyTop+dp(4),cx+dp(0.8f),bodyBottom-dp(2),paint);
        }
    }
}

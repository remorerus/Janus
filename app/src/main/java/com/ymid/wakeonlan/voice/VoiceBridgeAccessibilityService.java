package com.ymid.wakeonlan.voice;

import com.ymid.wakeonlan.BuildConfig;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.content.BroadcastReceiver;
import android.content.IntentFilter;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.ComponentName;
import android.provider.Settings;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.RouteInfo;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.content.SharedPreferences;
import androidx.preference.PreferenceManager;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.Observer;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonElement;
import com.ymid.wakeonlan.monitoring.HostReachability;
import com.ymid.wakeonlan.ping.Ping;
import com.ymid.wakeonlan.persistence.models.Device;
import com.ymid.wakeonlan.persistence.models.DeviceStatus;
import com.ymid.wakeonlan.persistence.repository.DeviceRepository;
import com.ymid.wakeonlan.security.AuthenticatedDeviceActionActivity;
import com.ymid.wakeonlan.security.DeviceActionExecutor;
import com.ymid.wakeonlan.voice.WinSshAgentClient;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.HttpURLConnection;
import java.net.URL;
import java.io.InputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.List;
import java.util.LinkedHashSet;
import com.ymid.wakeonlan.ui.list.status.DeviceStatusBoard;
import com.ymid.wakeonlan.ui.list.status.DeviceStatusListener;
import com.ymid.wakeonlan.ui.list.status.DeviceStatusSnapshot;
import com.ymid.wakeonlan.ui.list.status.pool.PingStatusTesterPool;
import com.ymid.wakeonlan.ui.list.status.pool.StatusTestType;
import com.ymid.wakeonlan.ui.list.status.pool.StatusTesterPool;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Loopback-only bridge used by the Rokid AIUI voice agent. */
public final class VoiceBridgeAccessibilityService extends AccessibilityService {
    private static final String TAG = "RevisionVoiceBridge";
    private static final int PORT = BuildConfig.VOICE_BRIDGE_STANDALONE ? 38768 : ("diagnostic".equals(BuildConfig.BUILD_TYPE) ? 38766 : 38761);
    private static final String BRIDGE_PREFS = "revision_voice_bridge";
    private static final String TOKEN_KEY = "access_token";
    private static volatile long serviceConnectedAtElapsedMs;
    private static final int MAX_AUTH_FAILURES = 5;
    private static final long AUTH_LOCKOUT_MS = 30_000L;
    private int authFailureCount;
    private long authBlockedUntilMs;

    /** Android-controlled Accessibility state; this app never enables it silently. */
    public static boolean isAccessibilityEnabled(Context context) {
        try {
            String enabled = Settings.Secure.getString(
                    context.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (enabled == null || enabled.isEmpty()) return false;
            ComponentName component = new ComponentName(
                    context.getApplicationContext(), VoiceBridgeAccessibilityService.class);
            String expected = component.flattenToString();
            for (String item : enabled.split(":")) {
                if (expected.equalsIgnoreCase(item.trim())) return true;
            }
        } catch (RuntimeException e) {
            Log.e(TAG, "Unable to read Android Accessibility state", e);
        }
        return false;
    }

    public static boolean isServiceConnected() {
        return instance != null;
    }

    public static boolean isMainServerRunning() {
        return isBridgeServerActive();
    }

    public static long getServiceConnectedDurationMs() {
        long connectedAt = serviceConnectedAtElapsedMs;
        return connectedAt == 0L ? 0L : Math.max(0L, android.os.SystemClock.elapsedRealtime() - connectedAt);
    }

    /** Open Android's user-controlled Accessibility screen; no permission is changed here. */
    private JsonObject openAccessibilitySettings() throws Exception {
        final boolean[] opened = new boolean[1];
        final String[] failure = new String[1];
        CountDownLatch latch = new CountDownLatch(1);
        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                Intent intent = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(intent);
                opened[0] = true;
            } catch (ActivityNotFoundException | SecurityException e) {
                failure[0] = e.getClass().getSimpleName();
            } catch (RuntimeException e) {
                failure[0] = e.getClass().getSimpleName();
            } finally {
                latch.countDown();
            }
        });
        if (!latch.await(4, TimeUnit.SECONDS)) return error("accessibility_settings_timeout");
        if (!opened[0]) {
            JsonObject response = error("accessibility_settings_unavailable");
            if (failure[0] != null) response.addProperty("detail", failure[0]);
            return response;
        }
        JsonObject response = new JsonObject();
        response.addProperty("ok", true);
        response.addProperty("opened", true);
        response.addProperty("accessibilityEnabled", isAccessibilityEnabled(this));
        return response;
    }

    /** Opens the exported launcher entry point of the companion app after PIN authentication. */
    private JsonObject openCompanionApplication() {
        final boolean[] opened = new boolean[1];
        final String[] failure = new String[1];
        CountDownLatch latch = new CountDownLatch(1);
        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                Intent launchIntent = null;
                String[] companionPackages = {"com.ymid.wakeonlan.diagnostic", "com.ymid.wakeonlan"};
                for (String packageName : companionPackages) {
                    launchIntent = getPackageManager().getLaunchIntentForPackage(packageName);
                    if (launchIntent != null) break;
                }
                if (launchIntent == null) {
                    failure[0] = "revision_companion_not_installed";
                    return;
                }
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                startActivity(launchIntent);
                opened[0] = true;
            } catch (RuntimeException e) {
                failure[0] = e.getClass().getSimpleName();
            } finally {
                latch.countDown();
            }
        });
        try {
            if (!latch.await(4, TimeUnit.SECONDS)) return error("app_open_timeout");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return error("app_open_interrupted");
        }
        if (!opened[0]) {
            JsonObject response = error("app_open_failed");
            if (failure[0] != null) response.addProperty("detail", failure[0]);
            return response;
        }
        JsonObject response = new JsonObject();
        response.addProperty("ok", true);
        response.addProperty("opened", true);
        response.addProperty("packageName", getPackageName());
        return response;
    }

    /** Returns a stable four-digit pairing PIN stored in app-private preferences. */
    public static boolean isBridgeEnabled(Context context) {
        return context.getApplicationContext()
                .getSharedPreferences(BRIDGE_PREFS, Context.MODE_PRIVATE)
                .getBoolean(BRIDGE_ENABLED_KEY, true);
    }

    /** Enables or disables only the local HTTP bridge; Accessibility remains under Android control. */
    public static void setBridgeEnabled(Context context, boolean enabled) {
        context.getApplicationContext()
                .getSharedPreferences(BRIDGE_PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(BRIDGE_ENABLED_KEY, enabled).apply();
        VoiceBridgeAccessibilityService service = instance;
        if (service != null) {
            if (enabled) {
                service.startWidgetPingMonitoring();
                service.startServer();
                service.bridgeWatchdogHandler.removeCallbacks(service.bridgeWatchdog);
                service.bridgeWatchdogHandler.postDelayed(service.bridgeWatchdog, 8_000L);
            } else {
                service.bridgeWatchdogHandler.removeCallbacks(service.bridgeWatchdog);
                service.stopWidgetPingMonitoring();
                service.stopServer();
            }
        }
    }

    public static boolean isBridgeServerActive() {
        VoiceBridgeAccessibilityService service = instance;
        ServerSocket socket = service == null ? null : service.serverSocket;
        return service != null && service.running && socket != null && socket.isBound() && !socket.isClosed();
    }

    public static synchronized String getOrCreateAccessToken(Context context) {
        SharedPreferences prefs = context.getApplicationContext()
                .getSharedPreferences(BRIDGE_PREFS, Context.MODE_PRIVATE);
        String token = prefs.getString(TOKEN_KEY, null);
        if (token != null && token.matches("\\d{4}")) return token;

        int pin = new SecureRandom().nextInt(10000);
        token = String.format(java.util.Locale.US, "%04d", pin);
        prefs.edit().putString(TOKEN_KEY, token).apply();
        return token;
    }

    /** Loopback bridge only; throttle failed PIN guesses to reduce the risk of a short PIN. */
    /**
     * First-use migration for the standalone Voice Bridge.
     *
     * The AIUI agent already holds the user's existing RE:Vision PIN and sends
     * it in X-Revision-Token. Use that same PIN to export the configuration
     * from the installed legacy companion, then import it into this package
     * before authenticating the original request. No PIN is reset or generated.
     *
     * Diagnostic RE:Vision uses 38766; Release uses 38761. 38763 is retained
     * only as a compatibility source for older installations.
     */
    private String tryImportLegacyVoiceConfig(String suppliedToken) {
        if (!BuildConfig.VOICE_BRIDGE_STANDALONE) return "not_standalone";
        if (suppliedToken == null || !suppliedToken.matches("\\d{4}")) return "pin_missing";
        android.content.SharedPreferences prefs = getSharedPreferences(BRIDGE_PREFS, MODE_PRIVATE);
        if (prefs.getBoolean("voice_config_imported", false)) return "already_imported";

        int[] legacyPorts = {38766, 38761, 38763};
        boolean exportRouteMissing = false;
        for (int legacyPort : legacyPorts) {
            HttpURLConnection connection = null;
            try {
                URL url = new URL("http://127.0.0.1:" + legacyPort + "/bridge/export");
                connection = (HttpURLConnection) url.openConnection();
                connection.setRequestMethod("GET");
                connection.setConnectTimeout(1200);
                connection.setReadTimeout(3500);
                connection.setUseCaches(false);
                connection.setRequestProperty("X-Revision-Token", suppliedToken);
                int status = connection.getResponseCode();

                if (status == 404) {
                    exportRouteMissing = true;
                    Log.w(TAG, "Legacy bridge on port " + legacyPort + " has no /bridge/export route");
                    continue;
                }
                if (status == 401) {
                    Log.w(TAG, "Legacy bridge on port " + legacyPort + " rejected the supplied PIN");
                    // A live legacy service rejected this PIN. Do not probe other
                    // installations with repeated guesses and trigger their lockout.
                    return "source_pin_rejected";
                }
                if (status != 200) {
                    Log.w(TAG, "Legacy export on port " + legacyPort + " returned HTTP " + status);
                    continue;
                }

                String rawSnapshot = readLegacyExportBody(connection);
                JsonObject snapshot = JsonParser.parseString(rawSnapshot).getAsJsonObject();
                String sourceToken = snapshot.has("accessToken")
                        ? snapshot.get("accessToken").getAsString() : "";
                if (!MessageDigest.isEqual(
                        sourceToken.getBytes(StandardCharsets.UTF_8),
                        suppliedToken.getBytes(StandardCharsets.UTF_8))) {
                    Log.w(TAG, "Legacy export token did not match the supplied PIN on port " + legacyPort);
                    return "source_pin_rejected";
                }

                JsonObject imported = importVoiceBridgeSnapshot(rawSnapshot, suppliedToken);
                boolean importOk = imported.has("ok") && imported.get("ok").getAsBoolean();
                if (!importOk) {
                    Log.e(TAG, "Legacy configuration import failed on port " + legacyPort
                            + ": " + imported);
                    return "snapshot_import_failed";
                }

                prefs.edit()
                        .putString(TOKEN_KEY, suppliedToken)
                        .putBoolean("voice_config_imported", true)
                        .putLong("voice_config_imported_at", System.currentTimeMillis())
                        .putInt("voice_config_imported_from_port", legacyPort)
                        .commit();
                Log.i(TAG, "Imported existing RE:Vision configuration from 127.0.0.1:"
                        + legacyPort + "; original PIN preserved");
                return "imported";
            } catch (java.net.ConnectException | java.net.SocketTimeoutException unavailable) {
                Log.i(TAG, "Legacy bridge not reachable on port " + legacyPort);
            } catch (Exception failure) {
                Log.w(TAG, "Legacy configuration migration failed on port " + legacyPort,
                        failure);
            } finally {
                if (connection != null) connection.disconnect();
            }
        }
        if (exportRouteMissing) return "legacy_export_route_missing";
        return "legacy_bridge_unavailable";
    }

    private static String readLegacyExportBody(HttpURLConnection connection) throws Exception {
        try (InputStream input = connection.getInputStream();
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int total = 0;
            int count;
            while ((count = input.read(buffer)) != -1) {
                total += count;
                if (total > 262144) throw new IllegalStateException("legacy_snapshot_too_large");
                output.write(buffer, 0, count);
            }
            return output.toString("UTF-8");
        }
    }

    private synchronized boolean isAuthorized(String suppliedToken) {
        long now = System.currentTimeMillis();
        if (now < authBlockedUntilMs) return false;
        if (suppliedToken == null) {
            registerAuthFailure(now);
            return false;
        }
        byte[] expected = getOrCreateAccessToken(this).getBytes(StandardCharsets.UTF_8);
        byte[] supplied = suppliedToken.getBytes(StandardCharsets.UTF_8);
        boolean valid = MessageDigest.isEqual(expected, supplied);
        if (valid) {
            authFailureCount = 0;
            authBlockedUntilMs = 0L;
        } else {
            registerAuthFailure(now);
        }
        return valid;
    }

    private void registerAuthFailure(long now) {
        authFailureCount++;
        if (authFailureCount >= MAX_AUTH_FAILURES) {
            authFailureCount = 0;
            authBlockedUntilMs = now + AUTH_LOCKOUT_MS;
        }
    }

    private static volatile VoiceBridgeAccessibilityService instance;
    private static final String BRIDGE_ENABLED_KEY = "bridge_enabled";
    private volatile boolean running;
    private volatile ServerSocket serverSocket;
    private volatile Thread serverThread;
    private volatile String pendingWifiTarget;
    private volatile Boolean pendingWifiEnabled;
    private volatile long pendingWifiSelectionUntilMs;
    private volatile boolean pendingWifiSelectionClicked;
    private volatile int pendingWifiScrollSteps;
    private volatile long lastDiagLogMs;

    // Cached ICMP result for the default IPv4 gateway of the active Wi-Fi network.
    // The cache is refreshed on demand by existing Wi-Fi status reads, not by a new timer.
    private static final long WIFI_GATEWAY_PING_CACHE_MS = 10_000L;
    private final AtomicBoolean wifiGatewayPingRunning = new AtomicBoolean(false);
    private volatile String wifiGatewayPingAddress;
    private volatile String wifiGatewayPingState = "unavailable";
    private volatile Long wifiGatewayPingMs;
    private volatile long wifiGatewayPingMeasuredAtMs;

    // Keep the existing PingStatusTesterPool alive for the persistent Ping History widget.
    // The widget is another subscriber, not a second polling loop.
    private final Handler widgetPingHandler = new Handler(Looper.getMainLooper());
    private LiveData<List<Device>> widgetDevicesLiveData;
    private Observer<List<Device>> widgetDevicesObserver;
    private volatile boolean widgetPingMonitoringEnabled;
    private int widgetPingDeviceCount;

    // Recover the loopback HTTP listener if its worker exits while Android keeps
    // the AccessibilityService bound. Android still owns service enable/disable.
    private final Handler bridgeWatchdogHandler = new Handler(Looper.getMainLooper());
    private final Runnable bridgeWatchdog = new Runnable() {
        @Override public void run() {
            if (!isBridgeEnabled(VoiceBridgeAccessibilityService.this)) {
                stopServer();
                return;
            }
            Thread worker = serverThread;
            if (!running || worker == null || !worker.isAlive()) {
                Log.w(TAG, "Voice bridge watchdog: restarting inactive HTTP listener");
                startServer();
            }
            bridgeWatchdogHandler.postDelayed(this, 8_000L);
        }
    };

    /**
     * Subscribe the persistent widget to the same one-second ping pool used by device cards.
     * No extra ping scheduler is created; the pool shares one StatusTestItem per device.
     */
    private void startWidgetPingMonitoring() {
        if (!isBridgeEnabled(this) || widgetDevicesObserver != null) return;
        widgetPingMonitoringEnabled = true;
        try {
            widgetDevicesLiveData = DeviceRepository.getInstance(this).getAllAsObservable();
            widgetDevicesObserver = this::syncWidgetPingDevices;
            widgetDevicesLiveData.observeForever(widgetDevicesObserver);
            Log.i(TAG, "Ping History widget subscriber attached to shared ping pool");
        } catch (RuntimeException error) {
            widgetPingMonitoringEnabled = false;
            widgetDevicesObserver = null;
            widgetDevicesLiveData = null;
            Log.e(TAG, "Could not start Ping History widget subscriber", error);
        }
    }

    private void syncWidgetPingDevices(List<Device> devices) {
        if (!widgetPingMonitoringEnabled || !isBridgeEnabled(this)) return;
        StatusTesterPool pool = PingStatusTesterPool.getInstance(getApplicationContext());
        // Device edits can change their network profiles. Replace only this subscriber;
        // other consumers continue using their existing shared status items.
        pool.stopAllForType(StatusTestType.WIDGET);
        widgetPingDeviceCount = 0;
        if (devices == null) return;

        for (Device device : devices) {
            if (device == null) continue;
            final int deviceId = device.id;
            pool.schedule(device, new DeviceStatusListener() {
                @Override
                public void onStatusAvailable(DeviceStatus status) {
                    recordWidgetPingSnapshot(deviceId, new DeviceStatusSnapshot(status, null));
                }

                @Override
                public void onStatusSnapshotAvailable(DeviceStatusSnapshot snapshot) {
                    recordWidgetPingSnapshot(deviceId, snapshot);
                }
            }, StatusTestType.WIDGET);
            widgetPingDeviceCount++;
        }
        Log.i(TAG, "Ping History widget monitoring " + widgetPingDeviceCount + " saved device(s)");
    }

    private void recordWidgetPingSnapshot(int deviceId, DeviceStatusSnapshot snapshot) {
        if (snapshot == null || !widgetPingMonitoringEnabled) return;
        widgetPingHandler.post(() -> {
            if (widgetPingMonitoringEnabled) {
                DeviceStatusBoard.getInstance().record(deviceId, snapshot);
            }
        });
    }

    private void stopWidgetPingMonitoring() {
        widgetPingMonitoringEnabled = false;
        LiveData<List<Device>> source = widgetDevicesLiveData;
        Observer<List<Device>> observer = widgetDevicesObserver;
        if (source != null && observer != null) {
            source.removeObserver(observer);
        }
        widgetDevicesLiveData = null;
        widgetDevicesObserver = null;
        PingStatusTesterPool.getInstance(getApplicationContext()).stopAllForType(StatusTestType.WIDGET);
        widgetPingDeviceCount = 0;
    }

    @Override
    public void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        serviceConnectedAtElapsedMs = android.os.SystemClock.elapsedRealtime();
        Log.i(TAG, "ACCESSIBILITY_CONNECTED pid=" + android.os.Process.myPid()
                + " bridgeEnabled=" + isBridgeEnabled(this) + " port=" + PORT);
        if (BuildConfig.VOICE_BRIDGE_STANDALONE) VoiceBridgeRecoveryService.start(this);

        if (isBridgeEnabled(this)) {
            // RE:Widget owns the persistent Ping History display; keep its shared
            // ping-pool subscription active in both integrated and standalone builds.
            startWidgetPingMonitoring();
            startServer();
            bridgeWatchdogHandler.removeCallbacks(bridgeWatchdog);
            bridgeWatchdogHandler.postDelayed(bridgeWatchdog, 8_000L);
        } else {
            Log.i(TAG, "Voice bridge disabled in RE:Vision settings");
        }
    }

    private static String norm(CharSequence s) {
        return s == null ? "" : s.toString().trim().replace('\u00a0', ' ')
                .toLowerCase(java.util.Locale.ROOT);
    }

    private static boolean matchesSsidLabel(CharSequence value, String targetNorm) {
        String label = norm(value);
        if (label.equals(targetNorm)) return true;
        if (!label.startsWith(targetNorm) || label.length() <= targetNorm.length()) return false;

        char separator = label.charAt(targetNorm.length());
        // Settings variants append status details to the SSID. Do not match a
        // different SSID that merely begins with the requested name.
        if (separator == ',' || separator == ':' || separator == '(' || separator == '['
                || separator == '-' || separator == '–' || separator == '—'
                || separator == '·' || separator == '•' || separator == '\n') {
            return true;
        }
        if (Character.isWhitespace(separator)) {
            String suffix = label.substring(targetNorm.length()).trim();
            String[] knownStatus = {
                    "connected", "saved", "secured", "wifi", "wi-fi", "signal",
                    "подключено", "сохранено", "защищено", "сигнал", "уровень"
            };
            for (String status : knownStatus) {
                if (suffix.startsWith(status)) return true;
            }
        }
        return false;
    }

    private static boolean labelMatches(AccessibilityNodeInfo n, String targetNorm) {
        return n != null && (matchesSsidLabel(n.getText(), targetNorm)
                || matchesSsidLabel(n.getContentDescription(), targetNorm));
    }

    private static boolean clickMatchingWifiNode(AccessibilityNodeInfo node, String targetNorm) {
        if (node == null) return false;
        if (labelMatches(node, targetNorm)) {
            AccessibilityNodeInfo clickable = node;
            while (clickable != null && !clickable.isClickable()) clickable = clickable.getParent();
            if (clickable != null && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true;
            }
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            if (clickMatchingWifiNode(node.getChild(i), targetNorm)) return true;
        }
        return false;
    }

    private static boolean scrollForward(AccessibilityNodeInfo node) {
        if (node == null) return false;
        if (node.isScrollable() && node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) {
            return true;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            if (scrollForward(node.getChild(i))) return true;
        }
        return false;
    }

    private static boolean isWifiControlLabel(AccessibilityNodeInfo node) {
        if (node == null) return false;
        String label = norm(node.getText()) + " " + norm(node.getContentDescription());
        return (label.contains("wifi") || label.contains("вайфай") || label.contains("вайфи"))
                && !label.contains("hotspot") && !label.contains("tether")
                && !label.contains("calling") && !label.contains("direct");
    }

    private static boolean setWifiSwitchInTree(AccessibilityNodeInfo node, boolean enabled, boolean inWifiRow) {
        if (node == null) return false;
        boolean wifiRow = inWifiRow || isWifiControlLabel(node);
        if (wifiRow && node.isCheckable()) {
            if (node.isChecked() == enabled) return true;
            if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            if (setWifiSwitchInTree(node.getChild(i), enabled, wifiRow)) return true;
        }
        return false;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event != null && (event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                || event.getEventType() == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)) {
        }

        long now = System.currentTimeMillis();
        final Boolean desiredWifiEnabled = pendingWifiEnabled;
        if (desiredWifiEnabled != null && now <= pendingWifiSelectionUntilMs) {
            AccessibilityNodeInfo wifiRoot = getRootInActiveWindow();
            if (wifiRoot != null) {
                CharSequence packageName = wifiRoot.getPackageName();
                String pkg = packageName == null ? "" : packageName.toString();
                if ("com.android.settings".equals(pkg) || "com.android.systemui".equals(pkg)) {
                    if (setWifiSwitchInTree(wifiRoot, desiredWifiEnabled, false)) {
                        pendingWifiEnabled = null;
                        Log.i(TAG, "Wi-Fi toggle: accessibility switch reached requested state " + desiredWifiEnabled + " in " + pkg);
                        return;
                    }
                }
            }
        } else if (desiredWifiEnabled != null) {
            pendingWifiEnabled = null;
        }

        final String target = pendingWifiTarget;
        if (target == null) return;
        if (now > pendingWifiSelectionUntilMs) {
            pendingWifiTarget = null;
            return;
        }
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;
        CharSequence packageName = root.getPackageName();
        String pkg = packageName == null ? "" : packageName.toString();
        if (!"com.android.settings".equals(pkg) && !"com.android.systemui".equals(pkg)) {
            if (now - lastDiagLogMs > 2000) {
                lastDiagLogMs = now;
                Log.w(TAG, "Wi-Fi select: unexpected foreground package " + pkg);
            }
            return;
        }
        String targetNorm = norm(target);
        List<AccessibilityNodeInfo> matches = root.findAccessibilityNodeInfosByText(target);
        int candidates = matches == null ? 0 : matches.size();
        if (matches != null) {
            for (AccessibilityNodeInfo match : matches) {
                if (!labelMatches(match, targetNorm)) continue;
                AccessibilityNodeInfo clickable = match;
                while (clickable != null && !clickable.isClickable()) clickable = clickable.getParent();
                if (clickable != null && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    pendingWifiTarget = null;
                    pendingWifiSelectionClicked = true;
                    Log.i(TAG, "Wi-Fi select: clicked matching row for " + target + " in " + pkg);
                    return;
                }
            }
        }
        // Some firmware exposes the SSID only in a nested content description,
        // or combines it with a status label. Walk the full accessibility tree
        // as a fallback instead of relying only on findAccessibilityNodeInfosByText.
        if (clickMatchingWifiNode(root, targetNorm)) {
            pendingWifiTarget = null;
            pendingWifiSelectionClicked = true;
            Log.i(TAG, "Wi-Fi select: clicked row via accessibility tree for " + target + " in " + pkg);
            return;
        }
        // The SSID may be below the fold on the small glasses display.
        if (pendingWifiScrollSteps < 12 && scrollForward(root)) {
            pendingWifiScrollSteps++;
            Log.i(TAG, "Wi-Fi select: scrolled, step " + pendingWifiScrollSteps
                    + ", candidates=" + candidates);
        } else if (now - lastDiagLogMs > 2000) {
            lastDiagLogMs = now;
            Log.w(TAG, "Wi-Fi select: target not found in " + pkg + " (candidates=" + candidates + ")");
        }
    }

    @Override
    public void onInterrupt() {
        // Android may interrupt accessibility event delivery without unbinding the
        // service. Keep the loopback HTTP bridge alive; stop it only on unbind/destroy.
        Log.w(TAG, "ACCESSIBILITY_INTERRUPTED; keeping voice HTTP bridge running");
    }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        Log.w(TAG, "ACCESSIBILITY_UNBOUND pid=" + android.os.Process.myPid()
                + " connectedForMs=" + getServiceConnectedDurationMs());
        serviceConnectedAtElapsedMs = 0L;
        bridgeWatchdogHandler.removeCallbacks(bridgeWatchdog);
        stopWidgetPingMonitoring();

        stopServer();
        if (instance == this) instance = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        Log.w(TAG, "ACCESSIBILITY_DESTROYED pid=" + android.os.Process.myPid()
                + " connectedForMs=" + getServiceConnectedDurationMs());
        serviceConnectedAtElapsedMs = 0L;
        bridgeWatchdogHandler.removeCallbacks(bridgeWatchdog);
        stopWidgetPingMonitoring();

        stopServer();
        if (instance == this) instance = null;
        super.onDestroy();
    }

    private synchronized void startServer() {
        if (serverThread != null && serverThread.isAlive()) return;
        Log.i(TAG, "BRIDGE_SERVER_START_REQUEST pid=" + android.os.Process.myPid() + " port=" + PORT);
        running = true;
        serverThread = new Thread(this::serve, "revision-voice-http");
        serverThread.start();
    }

    private synchronized void stopServer() {
        Log.w(TAG, "BRIDGE_SERVER_STOP_REQUEST pid=" + android.os.Process.myPid() + " port=" + PORT);
        // Do not clear serverThread here. The worker may still be unwinding from
        // accept()/backoff sleep; dropping the reference lets a reconnect start a
        // second worker while the first one is still alive. Keep the reference
        // until serve() clears it in its finally/exit path.
        running = false;
        ServerSocket socket = serverSocket;
        serverSocket = null;
        if (socket != null) {
            try { socket.close(); } catch (Exception ignored) { }
        }
        Thread worker = serverThread;
        if (worker != null) worker.interrupt();
    }

    /**
     * Keep the loopback endpoint alive for the full lifetime of the Accessibility service.
     *
     * R08's watchdog demonstrates why a single start attempt is not enough on Rokid firmware:
     * transient port conflicts and service restarts happen. Retry bind/accept failures with
     * bounded backoff instead of leaving a dead serverThread behind until Android reconnects us.
     */
    private void serve() {
        long retryDelayMs = 1_000L;
        while (running) {
            try (ServerSocket listener = new ServerSocket()) {
                listener.setReuseAddress(true);
                listener.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT), 8);
                serverSocket = listener;
                retryDelayMs = 1_000L;
                Log.i(TAG, "BRIDGE_SERVER_LISTENING pid=" + android.os.Process.myPid()
                        + " port=" + PORT + " thread=" + Thread.currentThread().getName());

                while (running) {
                    try (Socket client = listener.accept()) {
                        client.setSoTimeout(10_000);
                        handle(client);
                    } catch (java.net.SocketException e) {
                        if (running) Log.w(TAG, "Voice bridge listener interrupted; will retry", e);
                        break;
                    } catch (Exception e) {
                        if (running) Log.w(TAG, "Voice bridge request failed", e);
                    }
                }
            } catch (Exception e) {
                if (running) Log.e(TAG, "BRIDGE_SERVER_BIND_FAILED pid=" + android.os.Process.myPid()
                        + " port=" + PORT + "; retrying", e);
            } finally {
                serverSocket = null;
            }

            if (running) {
                try {
                    Thread.sleep(retryDelayMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    if (!running) break;
                }
                retryDelayMs = Math.min(retryDelayMs * 2L, 30_000L);
            }
        }

        synchronized (this) {
            if (serverThread == Thread.currentThread()) serverThread = null;
        }
        Log.i(TAG, "Voice bridge server loop stopped");
    }

    private void handle(Socket socket) throws Exception {
        if (socket.getInetAddress() == null || !socket.getInetAddress().isLoopbackAddress()) {
            writeResponse(socket.getOutputStream(), 403, error("loopback_only"));
            return;
        }
        BufferedInputStream input = new BufferedInputStream(socket.getInputStream());
        ByteArrayOutputStream headerBytes = new ByteArrayOutputStream();
        int matched = 0;
        int value;
        while ((value = input.read()) != -1 && headerBytes.size() < 8192) {
            headerBytes.write(value);
            if (matched == 0 && value == 13) matched = 1;
            else if (matched == 1 && value == 10) matched = 2;
            else if (matched == 2 && value == 13) matched = 3;
            else if (matched == 3 && value == 10) { matched = 4; break; }
            else matched = value == 13 ? 1 : 0;
        }
        if (matched != 4) {
            writeResponse(socket.getOutputStream(), 400, error("invalid_http_headers"));
            return;
        }
        String headers = new String(headerBytes.toByteArray(), StandardCharsets.US_ASCII);
        String[] lines = headers.split("\\r\\n");
        String[] request = lines[0].split(" ");
        if (request.length < 2) {
            writeResponse(socket.getOutputStream(), 400, error("invalid_request"));
            return;
        }
        int contentLength = 0;
        String suppliedToken = null;
        for (String line : lines) {
            int separator = line.indexOf(':');
            if (separator <= 0) continue;
            String headerName = line.substring(0, separator).trim();
            String headerValue = line.substring(separator + 1).trim();
            if ("content-length".equalsIgnoreCase(headerName)) {
                contentLength = Integer.parseInt(headerValue);
            } else if ("x-revision-token".equalsIgnoreCase(headerName)) {
                suppliedToken = headerValue;
            }
        }
        if (contentLength < 0 || contentLength > 262144) {
            writeResponse(socket.getOutputStream(), 413, error("body_too_large"));
            return;
        }
        byte[] body = new byte[contentLength];
        int offset = 0;
        while (offset < contentLength) {
            int count = input.read(body, offset, contentLength - offset);
            if (count < 0) break;
            offset += count;
        }
        if (offset != contentLength) {
            writeResponse(socket.getOutputStream(), 400, error("incomplete_body"));
            return;
        }

        String method = request[0];
        String target = request[1];
        String path = target.split("\\?", 2)[0];
        Log.i(TAG, "HTTP " + method + " " + path);
        // CORS preflight is not an application action and does not bypass
        // authentication on the actual request.
        if ("OPTIONS".equals(method)) {
            writeResponse(socket.getOutputStream(), 200, new JsonObject());
            return;
        }
        boolean protectedEndpoint =
                ("GET".equals(method) && ("/devices".equals(path) || "/status".equals(path) || "/commands/registry".equals(path))) ||
                ("PUT".equals(method) && "/commands/registry".equals(path)) ||
                ("POST".equals(method) && ("/command".equals(path) || "/wifi".equals(path) || "/wifi/toggle".equals(path))) ||
                ("GET".equals(method) && ("/wifi/networks".equals(path) || "/wifi/trusted".equals(path) || "/wifi/command-names".equals(path) || "/windows/status".equals(path))) ||
                ("PUT".equals(method) && "/wifi/command-names".equals(path)) ||
                ("POST".equals(method) && ("/app/open".equals(path) || "/wifi".equals(path) || "/wifi/connect".equals(path) || "/wifi/toggle".equals(path))) ||
                ("POST".equals(method) && (path.startsWith("/windows/command/") || "/windows/execute".equals(path) || "/windows/ssh/execute".equals(path))) ||
                ("GET".equals(method) && "/bridge/export".equals(path)) ||
                ("POST".equals(method) && "/bridge/import".equals(path));
        boolean initialVoiceImport = BuildConfig.VOICE_BRIDGE_STANDALONE
                && "POST".equals(method) && "/bridge/import".equals(path)
                && !getSharedPreferences(BRIDGE_PREFS, MODE_PRIVATE).getBoolean("voice_config_imported", false);
        String migrationResult = "not_required";
        boolean voiceConfigImported = BuildConfig.VOICE_BRIDGE_STANDALONE
                && getSharedPreferences(BRIDGE_PREFS, MODE_PRIVATE)
                        .getBoolean("voice_config_imported", false);
        if (BuildConfig.VOICE_BRIDGE_STANDALONE && protectedEndpoint
                && !initialVoiceImport && !voiceConfigImported) {
            migrationResult = tryImportLegacyVoiceConfig(suppliedToken);
            voiceConfigImported = getSharedPreferences(BRIDGE_PREFS, MODE_PRIVATE)
                    .getBoolean("voice_config_imported", false);
        }
        boolean authorized = !protectedEndpoint;
        if (protectedEndpoint && initialVoiceImport) {
            try {
                JsonObject initialSnapshot = JsonParser.parseString(
                        new String(body, StandardCharsets.UTF_8)).getAsJsonObject();
                String initialToken = initialSnapshot.has("accessToken")
                        ? initialSnapshot.get("accessToken").getAsString() : "";
                authorized = suppliedToken != null && suppliedToken.matches("\\d{4}")
                        && suppliedToken.equals(initialToken);
            } catch (RuntimeException invalidSnapshot) {
                authorized = false;
            }
        } else if (protectedEndpoint) {
            authorized = isAuthorized(suppliedToken);
        }
        if (protectedEndpoint && !authorized) {
            if (BuildConfig.VOICE_BRIDGE_STANDALONE && !voiceConfigImported
                    && !initialVoiceImport && !"source_pin_rejected".equals(migrationResult)) {
                JsonObject migrationError = error("voice_config_migration_required");
                migrationError.addProperty("migrationStatus", migrationResult);
                migrationError.addProperty("sourcePortsTried", "38766,38761,38763");
                Log.w(TAG, "HTTP 503 for " + path + "; migrationStatus=" + migrationResult);
                writeResponse(socket.getOutputStream(), 503, migrationError);
            } else {
                Log.w(TAG, "HTTP 401 for " + path);
                writeResponse(socket.getOutputStream(), 401, error("unauthorized"));
            }
            return;
        }
        if ("GET".equals(method) && "/health".equals(path)) {
            JsonObject response = new JsonObject();
            response.addProperty("ok", true);
            response.addProperty("service", "RE:Vision");
            response.addProperty("port", PORT);
            response.addProperty("wifiRoute", true);
            response.addProperty("standaloneVoiceBridge", BuildConfig.VOICE_BRIDGE_STANDALONE);
            response.addProperty("configImported", getSharedPreferences(BRIDGE_PREFS, MODE_PRIVATE)
                    .getBoolean("voice_config_imported", false));
            response.addProperty("configImportedAt", getSharedPreferences(BRIDGE_PREFS, MODE_PRIVATE)
                    .getLong("voice_config_imported_at", 0L));
            response.addProperty("configImportedFromPort", getSharedPreferences(BRIDGE_PREFS, MODE_PRIVATE)
                    .getInt("voice_config_imported_from_port", 0));
            response.addProperty("accessibilityEnabled", isAccessibilityEnabled(this));
            response.addProperty("accessibilityConnected", instance != null);
            response.addProperty("mainServerRunning", isBridgeServerActive());
            response.addProperty("recoveryPort", BuildConfig.VOICE_BRIDGE_STANDALONE ? 38769 : ("diagnostic".equals(BuildConfig.BUILD_TYPE) ? 38767 : 38762));
            writeResponse(socket.getOutputStream(), 200, response);
        } else if ("POST".equals(method) && "/accessibility/settings".equals(path)) {
            writeResponse(socket.getOutputStream(), 200, openAccessibilitySettings());
        } else if ("POST".equals(method) && "/app/open".equals(path)) {
            writeResponse(socket.getOutputStream(), 200, openCompanionApplication());
        } else if ("GET".equals(method) && "/commands/registry".equals(path)) {
            writeResponse(socket.getOutputStream(), 200, readCommandRegistry());
        } else if ("PUT".equals(method) && "/commands/registry".equals(path)) {
            writeResponse(socket.getOutputStream(), 200, writeCommandRegistry(new String(body, StandardCharsets.UTF_8)));
        } else if ("GET".equals(method) && "/bridge/export".equals(path)) {
            if (BuildConfig.VOICE_BRIDGE_STANDALONE) {
                writeResponse(socket.getOutputStream(), 404, error("export_not_available_on_standalone_bridge"));
            } else {
                writeResponse(socket.getOutputStream(), 200, exportVoiceBridgeSnapshot());
            }
        } else if ("POST".equals(method) && "/bridge/import".equals(path)) {
            if (!BuildConfig.VOICE_BRIDGE_STANDALONE) {
                writeResponse(socket.getOutputStream(), 404, error("import_not_available_on_legacy_bridge"));
            } else {
                try {
                    JsonObject imported = importVoiceBridgeSnapshot(new String(body, StandardCharsets.UTF_8), suppliedToken);
                    writeResponse(socket.getOutputStream(), imported.has("ok") && imported.get("ok").getAsBoolean()
                            ? 200 : 400, imported);
                } catch (Exception importError) {
                    JsonObject response = error("voice_bridge_import_failed");
                    response.addProperty("detail", safeError(importError));
                    writeResponse(socket.getOutputStream(), 400, response);
                }
            }
        } else if (BuildConfig.VOICE_BRIDGE_STANDALONE
                && "GET".equals(method) && "/widget-data/dashboard".equals(path)) {
            // Read-only status data for the separately installed Bridge Lab widget gateway.
            // This listener is bound to 127.0.0.1; command and configuration endpoints remain PIN-protected.
            writeResponse(socket.getOutputStream(), 200, dashboardStatus());
        } else if (BuildConfig.VOICE_BRIDGE_STANDALONE
                && "GET".equals(method) && "/widget-data/ping-history".equals(path)) {
            // Read-only history only; does not execute network probes or device commands.
            writeResponse(socket.getOutputStream(), 200, pingHistoryStatus());
        } else if (BuildConfig.VOICE_BRIDGE_STANDALONE
                && "GET".equals(method) && ("/dashboard/status".equals(path) || "/ping/history".equals(path))) {
            writeResponse(socket.getOutputStream(), 404, error("visual_routes_owned_by_bridge_lab"));
        } else if ("GET".equals(method) && "/dashboard/status".equals(path)) {
            writeResponse(socket.getOutputStream(), 200, dashboardStatus());
        } else if ("GET".equals(method) && "/ping/history".equals(path)) {
            writeResponse(socket.getOutputStream(), 200, pingHistoryStatus());
        } else if ("GET".equals(method) && "/devices".equals(path)) {
            writeResponse(socket.getOutputStream(), 200, listDevices());
        } else if ("GET".equals(method) && "/status".equals(path)) {
            writeResponse(socket.getOutputStream(), 200, checkStatus(target));
        } else if ("POST".equals(method) && "/command".equals(path)) {
            writeResponse(socket.getOutputStream(), 200, executeCommand(new String(body, StandardCharsets.UTF_8)));
        } else if ("POST".equals(method) && "/wifi".equals(path)) {
            writeResponse(socket.getOutputStream(), 200, openWifiSettings());
        } else if ("POST".equals(method) && "/wifi/toggle".equals(path)) {
            writeResponse(socket.getOutputStream(), 200, openWifiTogglePanel(new String(body, StandardCharsets.UTF_8)));
        } else if ("GET".equals(method) && "/wifi/status".equals(path)) {
            writeResponse(socket.getOutputStream(), 200, wifiStatus());
        } else if ("GET".equals(method) && "/wifi/networks".equals(path)) {
            writeResponse(socket.getOutputStream(), 200, wifiNetworks());
        } else if ("GET".equals(method) && "/wifi/trusted".equals(path)) {
            writeResponse(socket.getOutputStream(), 200, trustedWifiNetworks());
        } else if ("GET".equals(method) && "/wifi/command-names".equals(path)) {
            writeResponse(socket.getOutputStream(), 200, readWifiCommandNamesLocal(this));
        } else if ("PUT".equals(method) && "/wifi/command-names".equals(path)) {
            writeResponse(socket.getOutputStream(), 200, writeWifiCommandNamesLocal(this, new String(body, StandardCharsets.UTF_8)));
        } else if ("POST".equals(method) && "/wifi/connect".equals(path)) {
            writeResponse(socket.getOutputStream(), 200, connectWifi(new String(body, StandardCharsets.UTF_8)));
        } else if ("GET".equals(method) && "/windows/status".equals(path)) {
            JsonObject response = new JsonObject();
            response.addProperty("ok", true);
            boolean configured = WindowsAgentClient.isAnyConfigured(this);
            response.addProperty("configured", configured);
            if (configured) {
                try { response.add("agent", JsonParser.parseString(
                        WindowsAgentClient.statusForDeviceName(this, "").toString()).getAsJsonObject()); }
                catch (Exception e) { response.addProperty("reachable", false); response.addProperty("error", safeError(e)); }
            } else { response.addProperty("reachable", false); response.addProperty("error", "windows_agent_not_paired"); }
            writeResponse(socket.getOutputStream(), 200, response);
        } else if ("POST".equals(method) && "/windows/execute".equals(path)) {
            try {
                JsonObject requestBody = JsonParser.parseString(new String(body, StandardCharsets.UTF_8)).getAsJsonObject();
                String phrase = requestBody.has("phrase") ? requestBody.get("phrase").getAsString() : "";
                String deviceName = requestBody.has("deviceName") ? requestBody.get("deviceName").getAsString() : "";
                java.util.ArrayList<String> alternatives = new java.util.ArrayList<>();
                if (requestBody.has("alternatives") && requestBody.get("alternatives").isJsonArray()) {
                    for (com.google.gson.JsonElement item : requestBody.getAsJsonArray("alternatives")) {
                        if (item != null && item.isJsonPrimitive()) {
                            String candidate = item.getAsString().trim();
                            if (!candidate.isEmpty() && candidate.length() <= 160
                                    && !candidate.equalsIgnoreCase(phrase) && alternatives.size() < 4
                                    && !alternatives.contains(candidate)) {
                                alternatives.add(candidate);
                            }
                        }
                    }
                }
                JsonObject response = JsonParser.parseString(
                        WindowsAgentClient.executePhraseForDeviceName(this, deviceName, phrase, alternatives).toString()).getAsJsonObject();
                response.addProperty("ok", true);
                writeResponse(socket.getOutputStream(), 200, response);
            } catch (Exception e) {
                JsonObject response = error("windows_agent_execute_failed");
                response.addProperty("detail", safeError(e));
                writeResponse(socket.getOutputStream(), 502, response);
            }
        } else if ("POST".equals(method) && "/windows/ssh/execute".equals(path)) {
            try {
                JsonObject requestBody = JsonParser.parseString(new String(body, StandardCharsets.UTF_8)).getAsJsonObject();
                String phrase = requestBody.has("phrase") ? requestBody.get("phrase").getAsString() : "";
                String deviceName = requestBody.has("deviceName") ? requestBody.get("deviceName").getAsString() : "STUDIO";
                JsonObject response = executeWinSshAgentPhrase(deviceName, phrase);
                writeResponse(socket.getOutputStream(), 200, response);
            } catch (Exception e) {
                JsonObject response = error("win_ssh_agent_execute_failed");
                response.addProperty("detail", safeError(e));
                writeResponse(socket.getOutputStream(), 502, response);
            }
        } else if ("POST".equals(method) && path.startsWith("/windows/command/")) {
            String action = path.substring("/windows/command/".length());
            try {
                String deviceName = "";
                try {
                    JsonObject requestBody = JsonParser.parseString(new String(body, StandardCharsets.UTF_8)).getAsJsonObject();
                    if (requestBody.has("deviceName")) deviceName = requestBody.get("deviceName").getAsString();
                } catch (Exception ignored) { }
                JsonObject response = JsonParser.parseString(
                        WindowsAgentClient.commandForDeviceName(this, deviceName, action).toString()).getAsJsonObject();
                response.addProperty("ok", true);
                writeResponse(socket.getOutputStream(), 200, response);
            } catch (Exception e) {
                JsonObject response = error("windows_agent_command_failed");
                response.addProperty("detail", safeError(e));
                writeResponse(socket.getOutputStream(), 502, response);
            }
        } else {
            writeResponse(socket.getOutputStream(), 404, error("not_found"));
        }
    }

    private JsonObject executeWinSshAgentPhrase(String deviceName, String phrase) throws Exception {
        if (phrase == null || phrase.trim().isEmpty()) return error("command_phrase_required");
        List<Device> devices = DeviceRepository.getInstance(this).getAll();
        String wanted = normalizeDeviceLookupName(deviceName == null || deviceName.trim().isEmpty() ? "STUDIO" : deviceName);
        Device selected = null;
        List<Device> sshCandidates = new java.util.ArrayList<>();
        for (Device device : devices) {
            if (device.name == null || device.sshKeyAlias == null || device.sshKeyAlias.isEmpty()) continue;
            sshCandidates.add(device);
            String stored = normalizeDeviceLookupName(device.name);
            if (stored.equalsIgnoreCase(wanted)) {
                selected = device;
                break;
            }
        }
        if (selected == null) {
            List<Device> partialMatches = new java.util.ArrayList<>();
            for (Device device : sshCandidates) {
                String stored = normalizeDeviceLookupName(device.name);
                if (stored.contains(wanted) || wanted.contains(stored)) partialMatches.add(device);
            }
            if (partialMatches.size() == 1) selected = partialMatches.get(0);
            else if (partialMatches.isEmpty() && sshCandidates.size() == 1) selected = sshCandidates.get(0);
        }
        if (selected == null) return error("ssh_device_not_found_or_ambiguous");
        JsonObject result = JsonParser.parseString(
                WinSshAgentClient.executePhrase(this, selected, phrase).toString()).getAsJsonObject();
        result.addProperty("device", selected.name);
        return result;
    }

    private static String safeError(Exception error) {
        String message = error == null ? "unknown_error" : error.getMessage();
        if (message == null) message = error.getClass().getSimpleName();
        return message.length() > 180 ? message.substring(0, 180) : message;
    }

    /**
     * Compact, authenticated snapshot for the persistent Rokid glasses home widget.
     * It reuses current device-card probe results when fresh and runs the same
     * key-authentication checks when the full RE:Vision app is not open.
     */
    /**
     * PIN-authenticated loopback export for first-run migration into the
     * independent Voice Bridge app. Private Android Keystore keys are excluded.
     */
    private JsonObject exportVoiceBridgeSnapshot() {
        JsonObject snapshot = new JsonObject();
        try {
            snapshot.addProperty("ok", true);
            snapshot.addProperty("schemaVersion", 1);
            snapshot.addProperty("exportedAt", System.currentTimeMillis());
            snapshot.addProperty("accessToken", getOrCreateAccessToken(this));
            snapshot.add("devices", new Gson().toJsonTree(DeviceRepository.getInstance(this).getAll()));
            snapshot.add("windowsAgents", new Gson().toJsonTree(
                    new com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry(this).getAll()));
            snapshot.add("commandRegistry", readCommandRegistryLocal(this));
            snapshot.add("wifiCommandNames", readWifiCommandNamesLocal(this));
            snapshot.add("trustedWifiNetworks", trustedWifiNetworksLocal(this));
            snapshot.addProperty("sshPrivateKeysExported", false);
            snapshot.addProperty("sshKeyMigrationRequired", true);
            return snapshot;
        } catch (RuntimeException failure) {
            JsonObject response = error("voice_bridge_export_failed");
            response.addProperty("detail", safeError(failure));
            return response;
        }
    }

    /**
     * Imports data into this package's own SQLCipher database and preferences.
     * The only non-transferable credentials are SSH private keys: fresh keys
     * are generated locally and their public halves are submitted to Windows Agent.
     */
    private JsonObject importVoiceBridgeSnapshot(String raw, String suppliedToken) throws Exception {
        if (!BuildConfig.VOICE_BRIDGE_STANDALONE) return error("standalone_voice_bridge_only");
        if (raw == null || raw.getBytes(StandardCharsets.UTF_8).length > 262144)
            return error("voice_bridge_snapshot_too_large");
        JsonObject snapshot = JsonParser.parseString(raw).getAsJsonObject();
        if (!snapshot.has("schemaVersion") || snapshot.get("schemaVersion").getAsInt() != 1
                || !snapshot.has("accessToken") || !snapshot.has("devices")
                || !snapshot.get("devices").isJsonArray()
                || !snapshot.has("windowsAgents") || !snapshot.get("windowsAgents").isJsonArray())
            return error("voice_bridge_snapshot_schema_invalid");
        JsonObject stableSnapshot = snapshot.deepCopy();
        stableSnapshot.remove("exportedAt");
        String snapshotFingerprint = android.util.Base64.encodeToString(
                MessageDigest.getInstance("SHA-256").digest(
                        stableSnapshot.toString().getBytes(StandardCharsets.UTF_8)),
                android.util.Base64.NO_WRAP);
        android.content.SharedPreferences bridgePrefs =
                getSharedPreferences(BRIDGE_PREFS, MODE_PRIVATE);
        if (snapshotFingerprint.equals(bridgePrefs.getString("voice_config_fingerprint", ""))) {
            JsonObject unchanged = new JsonObject();
            unchanged.addProperty("ok", true);
            unchanged.addProperty("imported", true);
            unchanged.addProperty("unchanged", true);
            unchanged.addProperty("message", "Конфигурация Voice Bridge уже актуальна.");
            return unchanged;
        }
        String sourceToken = snapshot.get("accessToken").getAsString().trim();
        if (!sourceToken.matches("\\d{4}") || suppliedToken == null || !sourceToken.equals(suppliedToken))
            return error("voice_bridge_snapshot_auth_invalid");
        if (snapshot.getAsJsonArray("devices").size() > 100
                || snapshot.getAsJsonArray("windowsAgents").size() > 100)
            return error("voice_bridge_snapshot_limit_exceeded");

        Device[] devices = new Gson().fromJson(snapshot.getAsJsonArray("devices"), Device[].class);
        if (devices == null) devices = new Device[0];
        int sshKeysCreated = 0;
        for (Device device : devices) {
            if (device == null || device.sshKeyAlias == null || device.sshKeyAlias.trim().isEmpty()) continue;
            String newAlias = com.ymid.wakeonlan.security.SshKeyManager.aliasFor(device.id);
            if (com.ymid.wakeonlan.security.SshKeyManager.getOpenSshPublicKey(newAlias) == null) {
                com.ymid.wakeonlan.security.SshKeyManager.generateKeyPair(newAlias);
                sshKeysCreated++;
            }
            device.sshKeyAlias = newAlias;
        }
        DeviceRepository.getInstance(this).replaceAllDevices(devices);

        com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry agentRegistry =
                new com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry(this);
        for (com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity existing : agentRegistry.getAll())
            agentRegistry.remove(existing.deviceId);
        com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity[] agents =
                new Gson().fromJson(snapshot.getAsJsonArray("windowsAgents"),
                        com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity[].class);
        if (agents != null) {
            for (com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity agent : agents) {
                if (agent == null || agent.deviceId == null || agent.deviceId.trim().isEmpty()) continue;
                agentRegistry.addPairedDevice(agent, agent.isDefault);
            }
        }

        android.content.SharedPreferences defaultPrefs =
                PreferenceManager.getDefaultSharedPreferences(getApplicationContext());
        java.util.HashSet<String> trusted = new java.util.HashSet<>();
        JsonObject trustedResponse = snapshot.has("trustedWifiNetworks")
                && snapshot.get("trustedWifiNetworks").isJsonObject()
                ? snapshot.getAsJsonObject("trustedWifiNetworks") : new JsonObject();
        if (trustedResponse.has("networks") && trustedResponse.get("networks").isJsonArray()) {
            for (JsonElement element : trustedResponse.getAsJsonArray("networks")) {
                if (element != null && element.isJsonObject()) {
                    String ssid = element.getAsJsonObject().has("ssid")
                            ? element.getAsJsonObject().get("ssid").getAsString().trim() : "";
                    if (!ssid.isEmpty()) trusted.add(ssid);
                }
            }
        }
        defaultPrefs.edit().putStringSet("pref_trusted_ssids", trusted).commit();
        if (snapshot.has("commandRegistry") && snapshot.get("commandRegistry").isJsonObject())
            writeCommandRegistryLocal(this, snapshot.getAsJsonObject("commandRegistry").toString());
        if (snapshot.has("wifiCommandNames") && snapshot.get("wifiCommandNames").isJsonObject())
            writeWifiCommandNamesLocal(this, snapshot.getAsJsonObject("wifiCommandNames").toString());

        getSharedPreferences(BRIDGE_PREFS, MODE_PRIVATE).edit()
                .putString("voice_config_fingerprint", snapshotFingerprint)
                .putString(TOKEN_KEY, sourceToken)
                .putBoolean("voice_config_imported", true)
                .putLong("voice_config_imported_at", System.currentTimeMillis())
                .commit();

        if (sshKeysCreated > 0) requestSshKeyApprovalAsync(devices);
        JsonObject response = new JsonObject();
        response.addProperty("ok", true);
        response.addProperty("imported", true);
        response.addProperty("deviceCount", devices.length);
        response.addProperty("windowsAgentCount", agents == null ? 0 : agents.length);
        response.addProperty("trustedWifiCount", trusted.size());
        response.addProperty("sshKeysCreated", sshKeysCreated);
        response.addProperty("sshKeyApprovalRequired", sshKeysCreated > 0);
        response.addProperty("message", sshKeysCreated > 0
                ? "Настройки перенесены. Для новых SSH-ключей требуется подтверждение на Windows Agent."
                : "Настройки Voice Bridge перенесены.");
        return response;
    }

    private void requestSshKeyApprovalAsync(Device[] devices) {
        new Thread(() -> {
            for (Device device : devices) {
                if (device == null || device.sshKeyAlias == null || device.sshKeyAlias.isEmpty()
                        || device.sshUsername == null || device.sshUsername.trim().isEmpty()) continue;
                try {
                    WindowsAgentClient.requestSshKeyApprovalForImportedPairing(this,
                            device, device.sshUsername, device.sshKeyAlias);
                    Log.i(TAG, "SSH public-key approval submitted for device id=" + device.id);
                } catch (Exception failure) {
                    Log.w(TAG, "SSH public-key approval could not be submitted for device id=" + device.id
                            + ": " + safeError(failure));
                }
            }
        }, "voice-bridge-ssh-key-migration").start();
    }

    private JsonObject dashboardStatus() {
        JsonObject response = new JsonObject();
        response.addProperty("ok", true);
        response.add("wifi", wifiStatus());
        response.addProperty("checkedAt", System.currentTimeMillis());
        JsonArray rows = new JsonArray();
        DeviceStatusBoard board = DeviceStatusBoard.getInstance();

        for (Device device : DeviceRepository.getInstance(this).getAll()) {
            JsonObject row = new JsonObject();
            row.addProperty("id", device.id);
            row.addProperty("name", device.name == null ? "" : device.name);

            String boardAddress = board.getLastActiveAddress(device.id);
            int sshState = board.getSshStatus(device.id);
            int agentState = board.getAgentStatus(device.id);
            long measuredAt = board.getServiceMeasuredAt(device.id);
            // Reuse card results only while they are genuinely recent. A home widget
            // must continue refreshing after the full Android app has been closed.
            boolean cacheFresh = measuredAt > 0L
                    && System.currentTimeMillis() - measuredAt < 6_000L;
            String verifiedAgentAddress = "";

            if (!cacheFresh) {
                JsonObject liveAgent = JsonParser.parseString(
                        WindowsAgentClient.liveStatusForDevice(this, device).toString()).getAsJsonObject();
                agentState = liveAgent.has("status") ? liveAgent.get("status").getAsInt() : 0;
                verifiedAgentAddress = liveAgent.has("address")
                        ? liveAgent.get("address").getAsString().trim() : "";
                String sshProbeAddress = !verifiedAgentAddress.isEmpty()
                        ? verifiedAgentAddress : boardAddress;
                sshState = DeviceConnectionStatusProbe.probeSsh(this, device, sshProbeAddress);
                board.recordConnectionServices(device.id, sshState, agentState);
            } else if (agentState == 1) {
                // The card's recent HMAC check has already authenticated the saved route.
                // Read its current registered endpoint only when we have that verified state.
                verifiedAgentAddress = WindowsAgentClient.currentAddressForDevice(this, device);
            }

            List<String> configuredAddresses =
                    com.ymid.wakeonlan.network.DeviceNetworkProfiles.statusAddresses(device);
            String chosenIp = "";
            boolean ipCurrent = false;

            // A Windows Agent IP is marked current only after the stored pairing
            // secret has successfully authenticated that exact discovered Agent.
            if (agentState == 1 && verifiedAgentAddress != null
                    && !verifiedAgentAddress.isEmpty()) {
                chosenIp = verifiedAgentAddress;
                ipCurrent = true;
            } else {
                LinkedHashSet<String> candidates = new LinkedHashSet<>();
                if (boardAddress != null && !boardAddress.trim().isEmpty())
                    candidates.add(boardAddress.trim());
                candidates.addAll(configuredAddresses);
                if (device.sshAddress != null && !device.sshAddress.trim().isEmpty())
                    candidates.add(device.sshAddress.trim());

                int attempted = 0;
                for (String candidate : candidates) {
                    if (candidate == null || candidate.trim().isEmpty() || attempted++ >= 2) continue;
                    if (HostReachability.INSTANCE.isReachable(candidate.trim())) {
                        chosenIp = candidate.trim();
                        ipCurrent = true;
                        break;
                    }
                }
            }

            if (chosenIp.isEmpty()) {
                if (boardAddress != null && !boardAddress.trim().isEmpty()) chosenIp = boardAddress.trim();
                else if (!configuredAddresses.isEmpty()) chosenIp = configuredAddresses.get(0);
                else if (device.sshAddress != null) chosenIp = device.sshAddress.trim();
            }

            boolean reachable = ipCurrent || sshState == 1 || sshState == 2
                    || agentState == 1 || agentState == 2 || agentState == 3;
            row.addProperty("online", reachable);
            row.addProperty("ip", chosenIp);
            row.addProperty("ipCurrent", ipCurrent);
            row.addProperty("ssh", sshState);
            row.addProperty("agent", agentState);
            rows.add(row);
        }
        response.add("devices", rows);
        return response;
    }

    /** Lightweight read-only snapshot for the Ping History widget; it performs no network probes. */
    private JsonObject pingHistoryStatus() {
        JsonObject response = new JsonObject();
        response.addProperty("ok", true);
        response.addProperty("checkedAt", System.currentTimeMillis());
        JsonArray rows = new JsonArray();
        DeviceStatusBoard board = DeviceStatusBoard.getInstance();

        for (Device device : DeviceRepository.getInstance(this).getAll()) {
            JsonObject row = new JsonObject();
            row.addProperty("id", device.id);
            row.addProperty("name", device.name == null ? "" : device.name);
            row.addProperty("state", board.getStatus(device.id).name().toLowerCase(java.util.Locale.ROOT));

            List<Long> history = board.getLatencyHistory(device.id);
            JsonArray samples = new JsonArray();
            for (Long sample : history) {
                if (sample != null) samples.add(sample);
            }
            row.add("samplesMs", samples);
            if (!history.isEmpty()) row.addProperty("latestMs", history.get(history.size() - 1));
            rows.add(row);
        }
        response.add("devices", rows);
        return response;
    }

    private JsonObject listDevices() {
        JsonObject response = new JsonObject();
        response.addProperty("ok", true);
        JsonArray result = new JsonArray();
        for (Device device : DeviceRepository.getInstance(this).getAll()) {
            JsonObject item = new JsonObject();
            item.addProperty("id", device.id);
            item.addProperty("name", device.name);
            item.addProperty("canWake", device.macAddress != null && !device.macAddress.trim().isEmpty());
            item.addProperty("canShutdown", device.remoteShutdownEnabled);
            result.add(item);
        }
        response.add("devices", result);
        return response;
    }

    private JsonObject checkStatus(String target) throws Exception {
        String idValue = queryParameter(target, "deviceId");
        if (idValue == null) return error("deviceId_required");
        Device device = DeviceRepository.getInstance(this).getById(Integer.parseInt(idValue));
        if (device == null) return error("device_not_found");
        String host = HostReachability.INSTANCE.statusHost(device);
        if (host == null || host.trim().isEmpty()) return error("status_address_missing");
        JsonObject response = new JsonObject();
        response.addProperty("ok", true);
        response.addProperty("deviceId", device.id);
        response.addProperty("name", device.name);
        response.addProperty("online", HostReachability.INSTANCE.isReachable(host));
        response.addProperty("checkedHost", host);
        return response;
    }



    private boolean hasLocationPermission() {
        return Build.VERSION.SDK_INT < 23
                || checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                        == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    private boolean isLocationEnabledSafe() {
        try {
            android.location.LocationManager lm =
                    (android.location.LocationManager) getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) return false;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) return lm.isLocationEnabled();
            return lm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER)
                    || lm.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Android 10+ blocks ordinary apps targeting API 29+ from toggling Wi-Fi
     * with WifiManager.setWifiEnabled(). Open the system Wi-Fi controls and
     * explicitly report that the user must complete the requested change.
     */
    private JsonObject toggleWifi(String body) throws Exception {
        JsonObject request = JsonParser.parseString(body).getAsJsonObject();
        if (!request.has("enabled") || request.get("enabled").isJsonNull()) {
            return error("wifi_enabled_required");
        }

        boolean requestedEnabled;
        try {
            requestedEnabled = request.get("enabled").getAsBoolean();
        } catch (Exception e) {
            return error("wifi_enabled_invalid");
        }

        JsonObject current = wifiStatus();
        if (current.has("enabled") && current.get("enabled").getAsBoolean() == requestedEnabled) {
            current.addProperty("verified", true);
            current.addProperty("requestedEnabled", requestedEnabled);
            current.addProperty("requiresUserAction", false);
            return current;
        }

        JsonObject opened = openWifiSettings();
        if (!opened.has("ok") || !opened.get("ok").getAsBoolean()) {
            return opened;
        }
        opened.addProperty("requiresUserAction", true);
        opened.addProperty("verified", false);
        opened.addProperty("requestedEnabled", requestedEnabled);
        if (current.has("enabled")) opened.add("enabled", current.get("enabled"));
        opened.addProperty("message", requestedEnabled
                ? "Android требует подтверждения пользователя для включения Wi-Fi. Открыты системные настройки."
                : "Android требует подтверждения пользователя для выключения Wi-Fi. Открыты системные настройки.");
        return opened;
    }


    /** Finds only the IPv4 default gateway advertised by the active Wi-Fi network. */
    private static String defaultIpv4Gateway(LinkProperties linkProperties) {
        if (linkProperties == null) return null;
        try {
            for (RouteInfo route : linkProperties.getRoutes()) {
                if (route == null || !route.isDefaultRoute()) continue;
                InetAddress gateway = route.getGateway();
                if (gateway instanceof java.net.Inet4Address
                        && !gateway.isAnyLocalAddress()
                        && !gateway.isLoopbackAddress()
                        && !gateway.isLinkLocalAddress()) return gateway.getHostAddress();
            }
        } catch (RuntimeException error) {
            Log.w(TAG, "Could not read active Wi-Fi IPv4 gateway", error);
        }
        return null;
    }

    /** Runs one asynchronous ICMP probe for the active Wi-Fi gateway. */
    private void requestWifiGatewayPing(String gatewayAddress, Network wifiNetwork) {
        if (gatewayAddress == null || gatewayAddress.trim().isEmpty() || wifiNetwork == null) return;
        long now = System.currentTimeMillis();
        if (gatewayAddress.equals(wifiGatewayPingAddress)) {
            if ("checking".equals(wifiGatewayPingState)) return;
            if (wifiGatewayPingMeasuredAtMs > 0L
                    && now - wifiGatewayPingMeasuredAtMs < WIFI_GATEWAY_PING_CACHE_MS) return;
        }
        if (!wifiGatewayPingRunning.compareAndSet(false, true)) return;
        wifiGatewayPingAddress = gatewayAddress;
        wifiGatewayPingState = "checking";
        wifiGatewayPingMs = null;
        Thread probe = new Thread(() -> {
            CountDownLatch finished = new CountDownLatch(1);
            try {
                Ping ping = new Ping(InetAddress.getByName(gatewayAddress), new Ping.PingListener() {
                    @Override public void onPing(long timeMs) {
                        publishWifiGatewayPing(gatewayAddress, "ok", timeMs);
                        finished.countDown();
                    }
                    @Override public void onPingException(Exception error) {
                        publishWifiGatewayPing(gatewayAddress, "timeout", null);
                        finished.countDown();
                    }
                });
                ping.setTimeoutMs(1000);
                ping.setNetwork(wifiNetwork);
                ping.run();
                if (!finished.await(1300L, TimeUnit.MILLISECONDS))
                    publishWifiGatewayPing(gatewayAddress, "timeout", null);
            } catch (Exception error) {
                Log.w(TAG, "Wi-Fi gateway ping failed for " + gatewayAddress, error);
                publishWifiGatewayPing(gatewayAddress, "error", null);
            } finally {
                wifiGatewayPingRunning.set(false);
            }
        }, "revision-wifi-gateway-ping");
        probe.setDaemon(true);
        probe.start();
    }

    private void publishWifiGatewayPing(String gatewayAddress, String state, Long latencyMs) {
        if (!gatewayAddress.equals(wifiGatewayPingAddress)) return;
        wifiGatewayPingMs = latencyMs;
        wifiGatewayPingState = state;
        wifiGatewayPingMeasuredAtMs = System.currentTimeMillis();
    }

    private JsonObject wifiStatus() {
        JsonObject response = new JsonObject();
        WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        boolean enabled = false;
        boolean connected = false;
        String ssid = null;
        boolean permissionError = false;
        boolean ssidResolvedFromSavedNetworkId = false;
        WifiInfo activeWifiInfo = null;
        String ipAddress = null;
        String gatewayAddress = null;
        Network activeWifiNetwork = null;
        Boolean secured = null;

        try {
            enabled = wifi != null && wifi.isWifiEnabled();
        } catch (SecurityException e) {
            permissionError = true;
        }

        // Probe the active Wi-Fi network first. Keep this separate from the
        // legacy WifiManager fallback so one denied API does not suppress both.
        try {
            ConnectivityManager connectivity = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            Network active = connectivity == null ? null : connectivity.getActiveNetwork();
            NetworkCapabilities caps = active == null || connectivity == null
                    ? null : connectivity.getNetworkCapabilities(active);
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                connected = true;
                activeWifiNetwork = active;
                LinkProperties linkProperties = connectivity.getLinkProperties(active);
                if (linkProperties != null) {
                    gatewayAddress = defaultIpv4Gateway(linkProperties);
                    for (LinkAddress linkAddress : linkProperties.getLinkAddresses()) {
                        InetAddress address = linkAddress.getAddress();
                        if (address instanceof java.net.Inet4Address
                                && !address.isLoopbackAddress() && !address.isLinkLocalAddress()) {
                            ipAddress = address.getHostAddress();
                            break;
                        }
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                        && caps.getTransportInfo() instanceof WifiInfo) {
                    activeWifiInfo = (WifiInfo) caps.getTransportInfo();
                    ssid = activeWifiInfo.getSSID();
                }
            }
        } catch (SecurityException e) {
            permissionError = true;
        } catch (Exception e) {
            Log.w(TAG, "Could not read active Wi-Fi network", e);
        }

        if (wifi != null) {
            try {
                WifiInfo info = wifi.getConnectionInfo();
                if (activeWifiInfo == null) activeWifiInfo = info;
                if (info != null) {
                    int connectedNetworkId = info.getNetworkId();
                    if (connectedNetworkId >= 0) connected = true;
                    if (ssid == null || ssid.trim().isEmpty()) ssid = info.getSSID();
                    // Some Rokid firmware returns <unknown ssid> even though the active
                    // WifiInfo still exposes the saved networkId. Resolve that ID only
                    // against Android's own saved configuration list.
                    if ((ssid == null || ssid.trim().isEmpty()
                            || "<unknown ssid>".equalsIgnoreCase(ssid.trim()))
                            && connectedNetworkId >= 0 && hasLocationPermission()) {
                        List<android.net.wifi.WifiConfiguration> saved = wifi.getConfiguredNetworks();
                        if (saved != null) for (android.net.wifi.WifiConfiguration config : saved) {
                            if (config != null && config.networkId == connectedNetworkId && config.SSID != null) {
                                ssid = config.SSID;
                                ssidResolvedFromSavedNetworkId = true;
                                break;
                            }
                        }
                    }
                }
            } catch (SecurityException e) {
                permissionError = true;
            } catch (Exception e) {
                Log.w(TAG, "Could not read legacy Wi-Fi connection info", e);
            }
        }

        // Some firmware exposes the active IPv4 address through WifiInfo even when
        // ConnectivityManager does not return LinkProperties for the Wi-Fi network.
        if ((ipAddress == null || ipAddress.isEmpty()) && activeWifiInfo != null) {
            int legacyIp = activeWifiInfo.getIpAddress();
            if (legacyIp != 0) {
                ipAddress = (legacyIp & 0xff) + "." + ((legacyIp >> 8) & 0xff) + "."
                        + ((legacyIp >> 16) & 0xff) + "." + ((legacyIp >> 24) & 0xff);
            }
        }

        if (ssid != null) {
            ssid = ssid.trim();
            if (ssid.length() >= 2 && ssid.charAt(0) == '"' && ssid.charAt(ssid.length() - 1) == '"') {
                ssid = ssid.substring(1, ssid.length() - 1);
            }
            if ("<unknown ssid>".equalsIgnoreCase(ssid) || "unknown ssid".equalsIgnoreCase(ssid)
                    || "0x".equalsIgnoreCase(ssid) || "null".equalsIgnoreCase(ssid)) ssid = null;
        }

        int signalLevel = -1;
        int rssi = -127;
        if (activeWifiInfo != null) {
            try {
                rssi = activeWifiInfo.getRssi();
                if (rssi > -127) signalLevel = WifiManager.calculateSignalLevel(rssi, 4);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    secured = activeWifiInfo.getCurrentSecurityType() != WifiInfo.SECURITY_TYPE_OPEN;
                }
            } catch (SecurityException e) {
                permissionError = true;
            } catch (RuntimeException e) {
                Log.w(TAG, "Could not read Wi-Fi signal/security details", e);
            }
        }
        if (secured == null && wifi != null && activeWifiInfo != null
                && activeWifiInfo.getNetworkId() >= 0 && hasLocationPermission()) {
            try {
                List<android.net.wifi.WifiConfiguration> saved = wifi.getConfiguredNetworks();
                if (saved != null) for (android.net.wifi.WifiConfiguration config : saved) {
                    if (config == null || config.networkId != activeWifiInfo.getNetworkId()) continue;
                    boolean hasWepKey = false;
                    if (config.wepKeys != null) {
                        for (String key : config.wepKeys) if (key != null && !key.isEmpty()) hasWepKey = true;
                    }
                    boolean open = config.allowedKeyManagement.get(android.net.wifi.WifiConfiguration.KeyMgmt.NONE)
                            && !hasWepKey;
                    secured = !open;
                    break;
                }
            } catch (SecurityException e) {
                permissionError = true;
            } catch (RuntimeException e) {
                Log.w(TAG, "Could not determine saved Wi-Fi security", e);
            }
        }

        // A successful legacy WifiInfo fallback does not qualify: ping only when Android
        // explicitly identifies the active default network as Wi-Fi.
        if (connected && activeWifiNetwork != null && gatewayAddress != null) {
            requestWifiGatewayPing(gatewayAddress, activeWifiNetwork);
        }

        boolean permissionOk = hasLocationPermission();
        boolean locationOn = isLocationEnabledSafe();
        response.addProperty("locationPermission", permissionOk);
        response.addProperty("locationEnabled", locationOn);
        response.addProperty("permissionRequired", permissionError || !permissionOk);
        response.addProperty("ssidUnreadable", connected && (ssid == null || ssid.isEmpty()));
        response.addProperty("ssidResolvedFromSavedNetworkId", ssidResolvedFromSavedNetworkId);
        if (rssi > -127) response.addProperty("rssi", rssi);
        if (signalLevel >= 0) response.addProperty("signalLevel", signalLevel);
        if (secured != null) response.addProperty("secured", secured);
        response.addProperty("ok", true);
        response.addProperty("enabled", enabled);
        response.addProperty("connected", connected);
        if (ssid != null && !ssid.isEmpty()) response.addProperty("ssid", ssid);
        if (ipAddress != null && !ipAddress.isEmpty()) response.addProperty("ipAddress", ipAddress);
        if (gatewayAddress != null && !gatewayAddress.isEmpty()) {
            response.addProperty("gatewayAddress", gatewayAddress);
            String pingState = gatewayAddress.equals(wifiGatewayPingAddress)
                    ? wifiGatewayPingState : "checking";
            response.addProperty("gatewayPingState", pingState);
            if ("ok".equals(pingState) && wifiGatewayPingMs != null) {
                response.addProperty("gatewayPingMs", wifiGatewayPingMs);
            }
            if (gatewayAddress.equals(wifiGatewayPingAddress) && wifiGatewayPingMeasuredAtMs > 0L) {
                response.addProperty("gatewayPingAt", wifiGatewayPingMeasuredAtMs);
            }
        } else {
            response.addProperty("gatewayPingState", "unavailable");
        }
        String message = ssid != null && !ssid.isEmpty() ? "Connected to " + ssid
                : connected ? "Wi-Fi connected; SSID is hidden by Android or firmware."
                : !enabled ? "Wi-Fi is disabled."
                : "Wi-Fi is enabled but no active Wi-Fi connection was detected.";
        response.addProperty("message", message);
        return response;
    }

    /** Returns the latest Wi-Fi scan results when Android permissions allow it. */
    private JsonObject wifiNetworks() {
        return wifiNetworksLocal(this);
    }

    /** System Wi-Fi scan shared with the native command manager. */
    public static JsonObject wifiNetworksLocal(Context context) {
        WifiManager wifi = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wifi == null) return error("wifi_unavailable");
        try {
            if (context.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                JsonObject denied = error("wifi_scan_permission_required");
                denied.addProperty("permission", "ACCESS_FINE_LOCATION");
                denied.addProperty("message", "Разреши RE:Vision доступ к местоположению для сканирования Wi-Fi.");
                return denied;
            }
            boolean scanStarted = wifi.startScan();
            JsonArray networks = new JsonArray();
            for (android.net.wifi.ScanResult result : wifi.getScanResults()) {
                if (result == null || result.SSID == null || result.SSID.trim().isEmpty()) continue;
                JsonObject item = new JsonObject();
                item.addProperty("ssid", result.SSID);
                item.addProperty("signalLevel", result.level);
                item.addProperty("frequency", result.frequency);
                networks.add(item);
            }
            JsonObject response = new JsonObject();
            response.addProperty("ok", true);
            response.addProperty("scanStarted", scanStarted);
            response.add("networks", networks);
            response.addProperty("message", "Android may throttle scans; results can be from the latest completed scan.");
            return response;
        } catch (SecurityException e) {
            JsonObject denied = error("wifi_scan_permission_required");
            denied.addProperty("permission", "ACCESS_FINE_LOCATION");
            return denied;
        } catch (Exception e) {
            return error("wifi_scan_failed");
        }
    }

    private static final String COMMAND_REGISTRY_PREFS = "revision_command_registry";
    private static final String COMMAND_REGISTRY_KEY = "document";

    /** Read-only registry contract shared by the Android and Windows managers. */
    private JsonObject readCommandRegistry() {
        return readCommandRegistryLocal(this);
    }

    /** Shared app-private registry access for the native editor, even while Accessibility is off. */
    public static JsonObject readCommandRegistryLocal(Context context) {
        String raw = context.getSharedPreferences(COMMAND_REGISTRY_PREFS, Context.MODE_PRIVATE)
                .getString(COMMAND_REGISTRY_KEY, null);
        if (raw == null || raw.trim().isEmpty()) {
            JsonObject initial = new JsonObject();
            initial.addProperty("schemaVersion", 1);
            initial.addProperty("revision", 0);
            initial.addProperty("updatedAt", 0);
            JsonArray builtIns = new JsonArray();
            String[][] actions = {
                {"list", "Список устройств"}, {"status", "Статус устройства"},
                {"wake", "Включение устройства"}, {"shutdown", "Выключение устройства"},
                {"wifi_enable", "Включение Wi-Fi"}, {"wifi_disable", "Выключение Wi-Fi"},
                {"wifi", "Настройки Wi-Fi"}, {"wifi_connect", "Подключение к Wi-Fi"},
                {"wifi_status", "Статус Wi-Fi"}, {"wifi_list", "Список сетей Wi-Fi"},
                {"wifi_names", "Имена команд Wi-Fi"}, {"bridge_settings", "Настройки Voice Bridge"},
                {"show_widget", "Виджет состояния"}, {"windows_status", "Статус Windows Agent"},
                {"windows_lock", "Блокировка Windows"}, {"windows_launch", "Команда Windows Agent"},
                {"windows_ssh_launch", "Команда Windows по SSH"}, {"windows_shutdown", "Старое выключение Windows"},
                {"windows_restart", "Перезагрузка Windows"}, {"windows_cancel_shutdown", "Отмена выключения Windows"},
                {"open_app", "Открытие RE:Vision"}
            };
            for (String[] action : actions) {
                JsonObject item = new JsonObject();
                item.addProperty("id", "builtin-" + action[0]);
                item.addProperty("actionId", action[0]);
                item.addProperty("name", action[1]);
                item.add("phrases", new JsonArray());
                item.add("params", new JsonObject());
                item.addProperty("enabled", true);
                item.addProperty("source", "builtin_action");
                builtIns.add(item);
            }
            initial.add("commands", builtIns);
            initial.addProperty("ok", true);
            return initial;
        }
        try {
            JsonObject document = JsonParser.parseString(raw).getAsJsonObject();
            document.addProperty("ok", true);
            return document;
        } catch (Exception e) {
            Log.e(TAG, "Stored command registry is invalid; refusing to overwrite it", e);
            JsonObject response = error("command_registry_corrupt");
            response.addProperty("message", "Сохранённый каталог повреждён. Экспортируй резервную копию до восстановления.");
            return response;
        }
    }

    private static boolean isSupportedRegistryAction(String actionId) {
        if (actionId == null) return false;
        switch (actionId.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "list": case "status": case "wake": case "shutdown":
            case "wifi_enable": case "wifi_disable": case "wifi_toggle":
            case "wifi": case "wifi_connect": case "wifi_status": case "wifi_list":
            case "wifi_names": case "bridge_settings": case "show_widget":
            case "windows_status": case "windows_lock": case "windows_launch":
            case "windows_ssh_launch": case "windows_shutdown": case "windows_restart":
            case "windows_cancel_shutdown": case "open_app":
                return true;
            default:
                return false;
        }
    }

    private static String normalizeCommandAlias(String value) {
        if (value == null) return "";
        return java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFKC)
                .toLowerCase(java.util.Locale.ROOT).replace('ё', 'е')
                .replaceAll("[^\\\\p{L}\\\\p{N}]", "");
    }

    /** Validate and atomically persist the complete versioned registry document. */
    private JsonObject writeCommandRegistry(String raw) {
        return writeCommandRegistryLocal(this, raw);
    }

    /** Validate and persist the registry from the native app without requiring the voice listener. */
    public static JsonObject writeCommandRegistryLocal(Context context, String raw) {
        try {
            JsonObject document = JsonParser.parseString(raw).getAsJsonObject();
            if (!document.has("schemaVersion") || document.get("schemaVersion").getAsInt() != 1
                    || !document.has("commands") || !document.get("commands").isJsonArray()) {
                return error("command_registry_schema_invalid");
            }
            JsonArray commands = document.getAsJsonArray("commands");
            if (commands.size() > 500) return error("command_registry_too_many_commands");
            java.util.HashSet<String> ids = new java.util.HashSet<>();
            java.util.HashSet<String> aliases = new java.util.HashSet<>();
            for (com.google.gson.JsonElement element : commands) {
                if (!element.isJsonObject()) return error("command_registry_item_invalid");
                JsonObject item = element.getAsJsonObject();
                String id = item.has("id") ? item.get("id").getAsString().trim() : "";
                String actionId = item.has("actionId") ? item.get("actionId").getAsString().trim() : "";
                String name = item.has("name") ? item.get("name").getAsString().trim() : "";
                if (id.isEmpty() || id.length() > 80 || !ids.add(id)
                        || actionId.isEmpty() || actionId.length() > 100
                        || !isSupportedRegistryAction(actionId)
                        || name.isEmpty() || name.length() > 160) {
                    return error("command_registry_item_invalid");
                }
                if (item.has("params") && !item.get("params").isJsonObject())
                    return error("command_registry_params_invalid");
                if (item.has("ssid") && (!item.get("ssid").isJsonPrimitive()
                        || item.get("ssid").getAsString().length() > 128))
                    return error("command_registry_ssid_invalid");
                if (item.has("deviceName") && (!item.get("deviceName").isJsonPrimitive()
                        || item.get("deviceName").getAsString().length() > 160))
                    return error("command_registry_device_invalid");
                if (item.has("phrases")) {
                    if (!item.get("phrases").isJsonArray() || item.getAsJsonArray("phrases").size() > 100)
                        return error("command_registry_phrases_invalid");
                    for (com.google.gson.JsonElement phrase : item.getAsJsonArray("phrases")) {
                        if (!phrase.isJsonPrimitive() || phrase.getAsString().trim().isEmpty()
                                || phrase.getAsString().length() > 160)
                            return error("command_registry_phrase_invalid");
                    }
                }
                if (item.has("enabled") && (!item.get("enabled").isJsonPrimitive()
                        || !item.getAsJsonPrimitive("enabled").isBoolean()))
                    return error("command_registry_enabled_invalid");
                java.util.ArrayList<String> itemAliases = new java.util.ArrayList<>();
                itemAliases.add(name);
                if (item.has("phrases") && item.get("phrases").isJsonArray()) {
                    for (com.google.gson.JsonElement phrase : item.getAsJsonArray("phrases"))
                        itemAliases.add(phrase.getAsString());
                }
                for (String alias : itemAliases) {
                    String normalizedAlias = normalizeCommandAlias(alias);
                    if (normalizedAlias.isEmpty() || !aliases.add(normalizedAlias))
                        return error("command_registry_phrase_conflict");
                }
            }
            long currentRevision = context.getSharedPreferences(COMMAND_REGISTRY_PREFS, Context.MODE_PRIVATE)
                    .getLong("revision", 0L);
            document.addProperty("revision", currentRevision + 1L);
            document.addProperty("updatedAt", System.currentTimeMillis());
            String serialized = document.toString();
            if (serialized.getBytes(StandardCharsets.UTF_8).length > 65536)
                return error("command_registry_too_large");
            boolean saved = context.getSharedPreferences(COMMAND_REGISTRY_PREFS, Context.MODE_PRIVATE).edit()
                    .putString(COMMAND_REGISTRY_KEY, serialized)
                    .putLong("revision", currentRevision + 1L)
                    .commit();
            if (!saved) return error("command_registry_write_failed");
            document.addProperty("ok", true);
            return document;
        } catch (Exception e) {
            Log.w(TAG, "Rejected command registry update", e);
            return error("command_registry_json_invalid");
        }
    }

    private static final String WIFI_COMMAND_NAMES_PREFS = "revision_wifi_command_names";
    private static final String WIFI_COMMAND_NAMES_KEY = "mappings";

    /** Shared voice aliases for trusted Wi-Fi SSIDs. Used by AIUI and Command Manager. */
    public static JsonObject readWifiCommandNamesLocal(Context context) {
        String raw = PreferenceManager.getDefaultSharedPreferences(context.getApplicationContext())
                .getString(WIFI_COMMAND_NAMES_KEY, "[]");
        try {
            JsonArray mappings = JsonParser.parseString(raw).getAsJsonArray();
            JsonObject response = new JsonObject();
            response.addProperty("ok", true);
            response.add("mappings", mappings);
            response.addProperty("count", mappings.size());
            return response;
        } catch (Exception e) {
            JsonObject response = error("wifi_command_names_corrupt");
            response.addProperty("message", "Список имён Wi-Fi повреждён; исходные записи не перезаписаны.");
            return response;
        }
    }

    /** Validate aliases against the exact trusted SSID list before committing the full mapping set. */
    public static JsonObject writeWifiCommandNamesLocal(Context context, String raw) {
        try {
            JsonArray mappings;
            JsonElement parsed = JsonParser.parseString(raw);
            if (parsed.isJsonArray()) mappings = parsed.getAsJsonArray();
            else if (parsed.isJsonObject() && parsed.getAsJsonObject().has("mappings")
                    && parsed.getAsJsonObject().get("mappings").isJsonArray())
                mappings = parsed.getAsJsonObject().getAsJsonArray("mappings");
            else return error("wifi_command_names_schema_invalid");
            if (mappings.size() > 200) return error("wifi_command_names_too_many");

            java.util.Set<String> trusted = PreferenceManager.getDefaultSharedPreferences(context.getApplicationContext())
                    .getStringSet("pref_trusted_ssids", java.util.Collections.emptySet());
            java.util.Map<String, JsonObject> aliases = new java.util.HashMap<>();
            JsonArray clean = new JsonArray();
            for (JsonElement element : mappings) {
                if (!element.isJsonObject()) return error("wifi_command_mapping_invalid");
                JsonObject row = element.getAsJsonObject();
                String ssid = row.has("ssid") ? row.get("ssid").getAsString().trim() : "";
                String commandName = row.has("commandName") ? row.get("commandName").getAsString().trim() : "";
                if (ssid.isEmpty() || ssid.length() > 128 || trusted == null || !trusted.contains(ssid)
                        || commandName.isEmpty() || commandName.length() > 160)
                    return error("wifi_command_mapping_not_trusted");
                JsonArray phrases = row.has("phrases") && row.get("phrases").isJsonArray()
                        ? row.getAsJsonArray("phrases") : new JsonArray();
                if (phrases.size() > 100) return error("wifi_command_phrases_invalid");
                JsonObject cleanRow = new JsonObject();
                cleanRow.addProperty("id", row.has("id") ? row.get("id").getAsString() : java.util.UUID.randomUUID().toString());
                cleanRow.addProperty("ssid", ssid);
                cleanRow.addProperty("commandName", commandName);
                JsonArray cleanPhrases = new JsonArray();
                java.util.ArrayList<String> rowAliases = new java.util.ArrayList<>();
                rowAliases.add(commandName);
                for (JsonElement phrase : phrases) {
                    if (!phrase.isJsonPrimitive()) return error("wifi_command_phrase_invalid");
                    String value = phrase.getAsString().trim();
                    if (value.isEmpty() || value.length() > 160) return error("wifi_command_phrase_invalid");
                    rowAliases.add(value);
                    cleanPhrases.add(value);
                }
                for (String alias : rowAliases) {
                    String normalized = normalizeCommandAlias(alias);
                    if (normalized.isEmpty()) {
                        JsonObject invalid = error("wifi_command_phrase_invalid");
                        invalid.addProperty("message", "Фраза «" + alias
                                + "» не содержит распознаваемых букв или цифр.");
                        invalid.addProperty("currentSsid", ssid);
                        return invalid;
                    }
                    JsonObject previous = aliases.get(normalized);
                    if (previous != null) {
                        String previousSsid = previous.get("ssid").getAsString();
                        String previousPhrase = previous.get("phrase").getAsString();
                        String previousCommand = previous.get("commandName").getAsString();
                        JsonObject conflict = error("wifi_command_phrase_conflict");
                        conflict.addProperty("conflictingPhrase", alias);
                        conflict.addProperty("existingPhrase", previousPhrase);
                        conflict.addProperty("existingSsid", previousSsid);
                        conflict.addProperty("existingCommandName", previousCommand);
                        conflict.addProperty("currentSsid", ssid);
                        conflict.addProperty("currentCommandName", commandName);
                        String message = previousSsid.equals(ssid)
                                ? "Повтор фразы «" + alias + "» внутри команды для сети «" + ssid
                                    + "». Основная фраза или один из вариантов повторяется."
                                : "Фраза «" + alias + "» для сети «" + ssid
                                    + "» уже используется в команде сети «" + previousSsid
                                    + "» (совпавший вариант: «" + previousPhrase + "»).";
                        conflict.addProperty("message", message);
                        return conflict;
                    }
                    JsonObject aliasInfo = new JsonObject();
                    aliasInfo.addProperty("ssid", ssid);
                    aliasInfo.addProperty("phrase", alias);
                    aliasInfo.addProperty("commandName", commandName);
                    aliases.put(normalized, aliasInfo);
                }
                cleanRow.add("phrases", cleanPhrases);
                clean.add(cleanRow);
            }
            String serialized = clean.toString();
            boolean saved = PreferenceManager.getDefaultSharedPreferences(context.getApplicationContext()).edit()
                    .putString(WIFI_COMMAND_NAMES_KEY, serialized).commit();
            if (!saved) return error("wifi_command_names_write_failed");
            JsonObject response = new JsonObject();
            response.addProperty("ok", true);
            response.add("mappings", clean);
            response.addProperty("count", clean.size());
            return response;
        } catch (Exception e) {
            Log.w(TAG, "Rejected Wi-Fi command-name update", e);
            return error("wifi_command_names_json_invalid");
        }
    }

    /** Returns only SSIDs explicitly saved in RE:Vision → Доверенные сети. */
    private JsonObject trustedWifiNetworks() {
        return trustedWifiNetworksLocal(this);
    }

    /** Read trusted SSIDs directly from the app's saved settings. */
    public static JsonObject trustedWifiNetworksLocal(Context context) {
        java.util.Set<String> configured = PreferenceManager
                .getDefaultSharedPreferences(context.getApplicationContext())
                .getStringSet("pref_trusted_ssids", java.util.Collections.emptySet());
        java.util.ArrayList<String> sorted = new java.util.ArrayList<>();
        if (configured != null) {
            for (String value : configured) {
                if (value == null) continue;
                String ssid = value.trim();
                if (!ssid.isEmpty() && !sorted.contains(ssid)) sorted.add(ssid);
            }
        }
        java.util.Collections.sort(sorted, String.CASE_INSENSITIVE_ORDER);
        JsonArray networks = new JsonArray();
        for (String ssid : sorted) {
            JsonObject item = new JsonObject();
            item.addProperty("ssid", ssid);
            networks.add(item);
        }
        JsonObject response = new JsonObject();
        response.addProperty("ok", true);
        response.addProperty("source", "revision_trusted_ssids");
        response.addProperty("count", sorted.size());
        response.add("networks", networks);
        return response;
    }
    /**
     * Android 10+ blocks ordinary apps targeting API 29+ from enumerating or
     * enabling saved Wi-Fi configurations. This Rokid build targets API 28
     * so a user-granted FINE_LOCATION permission can use the legacy API.
     * Returns null when the SSID is not saved, preserving the system-picker fallback.
     */
    private JsonObject connectSavedWifiInBackground(String target) {
        if (getApplicationInfo().targetSdkVersion >= Build.VERSION_CODES.Q || !hasLocationPermission()) return null;
        WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wifi == null) return null;
        try {
            List<android.net.wifi.WifiConfiguration> configured = wifi.getConfiguredNetworks();
            if (configured == null || configured.isEmpty()) return null;
            android.net.wifi.WifiConfiguration match = null;
            for (android.net.wifi.WifiConfiguration candidate : configured) {
                if (candidate == null || candidate.SSID == null) continue;
                String savedSsid = candidate.SSID.trim();
                if (savedSsid.length() >= 2 && savedSsid.startsWith("\"") && savedSsid.endsWith("\""))
                    savedSsid = savedSsid.substring(1, savedSsid.length() - 1);
                if (target.equals(savedSsid)) { match = candidate; break; }
            }
            if (match == null) return null;
            boolean enabled = wifi.enableNetwork(match.networkId, true);
            boolean reconnecting = enabled && wifi.reconnect();
            if (!enabled || !reconnecting) return null;
            long deadline = System.currentTimeMillis() + 20_000L;
            while (System.currentTimeMillis() < deadline) {
                JsonObject status = wifiStatus();
                WifiInfo activeInfo = wifi.getConnectionInfo();
                boolean networkIdMatches = activeInfo != null && activeInfo.getNetworkId() == match.networkId;
                boolean ssidMatches = status.has("ssid") && target.equals(status.get("ssid").getAsString());
                if (status.has("connected") && status.get("connected").getAsBoolean()
                        && (ssidMatches || networkIdMatches)) {
                    if (!status.has("ssid")) status.addProperty("ssid", target);
                    status.addProperty("ssidResolvedFromSavedNetworkId", networkIdMatches && !ssidMatches);
                    status.addProperty("targetSsid", target);
                    status.addProperty("opened", false);
                    status.addProperty("alreadyConnected", false);
                    status.addProperty("backgroundConnect", true);
                    status.addProperty("verified", true);
                    status.addProperty("message", "Подключено к " + target + " в фоне. Системные настройки не открывались.");
                    return status;
                }
                try { Thread.sleep(500L); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            }
            JsonObject pending = new JsonObject();
            pending.addProperty("ok", true);
            pending.addProperty("opened", false);
            pending.addProperty("targetSsid", target);
            pending.addProperty("connected", false);
            pending.addProperty("verified", false);
            pending.addProperty("backgroundConnect", true);
            pending.addProperty("selectionPending", false);
            pending.addProperty("message", "Android принял команду фонового подключения к " + target + ", но соединение пока не подтверждено.");
            return pending;
        } catch (SecurityException e) {
            Log.w(TAG, "Background Wi-Fi connection requires permission", e);
            return null;
        } catch (Exception e) {
            Log.w(TAG, "Background Wi-Fi connection failed; using system picker", e);
            return null;
        }
    }
    /** Resolves voice aliases and opens Android's Wi-Fi picker; final selection remains user-approved. */
    private JsonObject connectWifi(String body) throws Exception {
        JsonObject request = JsonParser.parseString(body).getAsJsonObject();
        String requested = request.has("networkName") ? request.get("networkName").getAsString() : "";
        String normalized = requested.trim().toLowerCase(java.util.Locale.ROOT)
                .replace('ё', 'е').replaceAll("[^a-zа-я0-9]", "");
        String target = null;
        if ("студио".equals(normalized) || "studio".equals(normalized)) {
            target = "Studio";
        } else if ("локалнетворк".equals(normalized) || "localnetwork".equals(normalized)
                || "локалнетворк5g".equals(normalized) || "localnetwork5g".equals(normalized)) {
            target = "Local_Network_5G";
        } else if (request.has("ssid")) {
            target = request.get("ssid").getAsString().trim();
        } else if (!requested.trim().isEmpty()) {
            target = requested.trim();
        }
        if (target == null || target.isEmpty()) {
            JsonObject invalid = error("wifi_network_required");
            invalid.addProperty("message", "Назови сеть точным именем или выбери её в списке доверенных сетей.");
            return invalid;
        }

        // Voice commands may connect only to a network the user explicitly
        // added to RE:Vision → Доверенные сети. Match the SSID exactly.
        java.util.Set<String> trustedSsids = PreferenceManager
                .getDefaultSharedPreferences(getApplicationContext())
                .getStringSet("pref_trusted_ssids", java.util.Collections.emptySet());
        String trustedTarget = null;
        if (trustedSsids != null) {
            for (String trustedSsid : trustedSsids) {
                if (trustedSsid != null && trustedSsid.trim().equals(target)) {
                    trustedTarget = trustedSsid.trim();
                    break;
                }
            }
        }
        if (trustedTarget == null || trustedTarget.isEmpty()) {
            JsonObject denied = error("wifi_network_not_trusted");
            denied.addProperty("message", "Эта сеть не найдена в RE:Vision → Доверенные сети.");
            return denied;
        }
        target = trustedTarget;
        // Do not reopen Settings when the requested saved network is already active.
        JsonObject current = wifiStatus();
        if (current.has("connected") && current.get("connected").getAsBoolean()
                && current.has("ssid") && target.equals(current.get("ssid").getAsString())) {
            current.addProperty("targetSsid", target);
            current.addProperty("opened", true);
            current.addProperty("alreadyConnected", true);
            current.addProperty("message", "Уже подключено к " + target + ".");
            return current;
        }

        JsonObject background = connectSavedWifiInBackground(target);
        if (background != null) return background;

        pendingWifiSelectionClicked = false;
        pendingWifiScrollSteps = 0;
        pendingWifiTarget = target;
        pendingWifiSelectionUntilMs = System.currentTimeMillis() + 90_000L;
        JsonObject opened = openWifiSettings();
        if (!opened.has("ok") || !opened.get("ok").getAsBoolean()) {
            pendingWifiTarget = null;
            return opened;
        }

        // Accessibility events may arrive only after the AIUI voice card is dismissed.
        // Keep the target pending and return immediately; do not tell the user to select it manually
        // just because the AIUI page is still foreground or the connection takes longer than a few seconds.
        JsonObject result = new JsonObject();
        result.addProperty("ok", true);
        result.addProperty("opened", true);
        result.addProperty("targetSsid", target);
        result.addProperty("connected", false);
        result.addProperty("verified", false);
        result.addProperty("selectionClicked", pendingWifiSelectionClicked);
        result.addProperty("selectionPending", pendingWifiTarget != null);
        result.addProperty("selectionRequired", false);
        result.addProperty("message", pendingWifiSelectionClicked
                ? "Сеть " + target + " выбрана Android. Проверка подключения доступна отдельной командой."
                : "Список Wi-Fi открыт. Автоматический выбор сети " + target
                    + " ожидает, когда экран настроек станет активным. Закрой карточку голосового сообщения; сеть будет выбрана автоматически.");
        return result;
    }

    /**
     * Opens Android's Internet panel for an explicit user-confirmed Wi-Fi toggle.
     * Android 10+ blocks direct Wi-Fi toggling for ordinary apps targeting Q or newer.
     */
    /**
     * Try the legacy Wi-Fi toggle first. This app intentionally targets API 28,
     * so Android 10's target-29 restriction does not apply on supported firmware.
     * Always verify the resulting radio state before reporting success. If the
     * firmware refuses the call, open the system panel as an honest fallback.
     */
    private JsonObject openWifiTogglePanel(String body) throws Exception {
        boolean enabled;
        try {
            JsonObject request = JsonParser.parseString(body).getAsJsonObject();
            if (!request.has("enabled") || !request.get("enabled").isJsonPrimitive()) {
                return error("enabled_required");
            }
            enabled = request.get("enabled").getAsBoolean();
        } catch (Exception e) {
            return error("invalid_toggle_request");
        }

        WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wifi == null) return error("wifi_unavailable");

        boolean before;
        try {
            before = wifi.isWifiEnabled();
            if (before == enabled) {
                JsonObject current = wifiStatus();
                current.addProperty("requestedEnabled", enabled);
                current.addProperty("changed", false);
                current.addProperty("verified", true);
                current.addProperty("requiresUserAction", false);
                current.addProperty("message", enabled ? "Wi-Fi уже включён." : "Wi-Fi уже выключен.");
                return current;
            }
        } catch (SecurityException e) {
            Log.w(TAG, "Cannot read Wi-Fi state before toggle", e);
            before = !enabled;
        }

        boolean accepted = false;
        try {
            accepted = wifi.setWifiEnabled(enabled);
        } catch (RuntimeException e) {
            Log.w(TAG, "Direct Wi-Fi toggle rejected by firmware; opening system panel", e);
        }

        if (accepted) {
            long deadline = System.currentTimeMillis() + 12_000L;
            while (System.currentTimeMillis() < deadline) {
                try {
                    boolean actual = wifi.isWifiEnabled();
                    if (actual == enabled) {
                        JsonObject verified = wifiStatus();
                        verified.addProperty("requestedEnabled", enabled);
                        verified.addProperty("changed", actual != before);
                        verified.addProperty("verified", true);
                        verified.addProperty("requiresUserAction", false);
                        verified.addProperty("message", enabled ? "Wi-Fi включён; состояние проверено." : "Wi-Fi выключен; состояние проверено.");
                        return verified;
                    }
                    Thread.sleep(400L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (SecurityException e) {
                    Log.w(TAG, "Cannot verify Wi-Fi toggle", e);
                    break;
                }
            }
            // The request was accepted but the firmware did not reach the target
            // state in time. Do not claim success; fall through to the system UI.
        }

        pendingWifiEnabled = enabled;
        pendingWifiSelectionUntilMs = System.currentTimeMillis() + 20_000L;
        final boolean[] opened = new boolean[1];
        final String[] failure = new String[1];
        CountDownLatch latch = new CountDownLatch(1);
        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                Intent panel = new Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try {
                    startActivity(panel);
                    opened[0] = true;
                } catch (RuntimeException e) {
                    failure[0] = e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage());
                    try {
                        Intent settings = new Intent(Settings.ACTION_WIFI_SETTINGS)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(settings);
                        opened[0] = true;
                    } catch (Exception fallback) {
                        failure[0] += "; fallback: " + fallback.getClass().getSimpleName()
                                + ": " + String.valueOf(fallback.getMessage());
                    }
                }
            } catch (Exception e) {
                failure[0] = e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage());
            } finally {
                latch.countDown();
            }
        });
        if (!latch.await(4, TimeUnit.SECONDS)) {
            pendingWifiEnabled = null;
            return error("wifi_panel_timeout");
        }
        if (!opened[0]) {
            pendingWifiEnabled = null;
            JsonObject response = error("wifi_panel_unavailable");
            if (failure[0] != null) response.addProperty("detail", failure[0]);
            return response;
        }
        JsonObject response = new JsonObject();
        response.addProperty("ok", true);
        response.addProperty("opened", true);
        response.addProperty("requestedEnabled", enabled);
        response.addProperty("changed", false);
        response.addProperty("verified", false);
        response.addProperty("selectionPending", true);
        response.addProperty("requiresUserAction", false);
        response.addProperty("message", "Android system panel opened; RE:Vision will try to switch Wi-Fi through the enabled Accessibility service and verify the result.");
        return response;
    }

    /** Opens the Wi-Fi picker used by Rokid firmware; the user confirms the network. */
    private JsonObject openWifiSettings() throws Exception {
        final boolean[] opened = new boolean[1];
        final String[] mode = new String[1];
        final String[] failure = new String[1];
        CountDownLatch latch = new CountDownLatch(1);
        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                // Prefer the full Settings activity: its accessibility tree exposes
                // saved networks more consistently than the compact System UI panel.
                // Keep the panel as a fallback for Rokid firmware variants.
                Intent[] candidates = new Intent[] {
                    new Intent(Settings.ACTION_WIFI_SETTINGS).setPackage("com.android.settings"),
                    new Intent().setComponent(new ComponentName(
                            "com.android.settings",
                            "com.android.settings.Settings$WifiSettingsActivity")),
                    new Intent(Settings.ACTION_WIFI_SETTINGS),
                    new Intent(Settings.Panel.ACTION_WIFI).setPackage("com.android.systemui"),
                    new Intent(Settings.Panel.ACTION_WIFI),
                    new Intent(Settings.ACTION_WIRELESS_SETTINGS)
                };
                String[] modes = new String[] {
                    "settings", "settings", "settings", "panel", "panel", "network_settings"
                };
                for (int i = 0; i < candidates.length; i++) {
                    Intent candidate = candidates[i].addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    try {
                        startActivity(candidate);
                        opened[0] = true;
                        mode[0] = modes[i];
                        break;
                    } catch (ActivityNotFoundException | SecurityException e) {
                        failure[0] = e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage());
                    } catch (RuntimeException e) {
                        failure[0] = e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage());
                    }
                }
            } catch (Exception e) {
                failure[0] = e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage());
            } finally {
                latch.countDown();
            }
        });
        if (!latch.await(4, TimeUnit.SECONDS)) return error("wifi_settings_timeout");
        if (!opened[0]) {
            JsonObject response = error("wifi_settings_unavailable");
            if (failure[0] != null) response.addProperty("detail", failure[0]);
            return response;
        }
        JsonObject response = new JsonObject();
        response.addProperty("ok", true);
        response.addProperty("opened", true);
        response.addProperty("mode", mode[0]);
        response.addProperty("message", "Wi-Fi controls opened; user must select a network.");
        return response;
    }

    private JsonObject executeCommand(String body) throws Exception {
        JsonObject request = JsonParser.parseString(body).getAsJsonObject();
        String action = request.has("action") ? request.get("action").getAsString() : "";
        if (!"wake".equalsIgnoreCase(action) && !"shutdown".equalsIgnoreCase(action)) {
            return error("unsupported_action");
        }
        List<Device> devices = DeviceRepository.getInstance(this).getAll();
        Device selected = null;
        if (request.has("deviceId")) {
            int id = request.get("deviceId").getAsInt();
            for (Device device : devices) if (device.id == id) selected = device;
        } else if (request.has("device")) {
            String name = normalizeDeviceLookupName(request.get("device").getAsString());
            for (Device device : devices) {
                if (device.name == null) continue;
                String storedName = normalizeDeviceLookupName(device.name);
                // Ignore diagnostic noise before a valid decoded device-name suffix.
                if (storedName.equalsIgnoreCase(name) || name.endsWith(storedName)) {
                    selected = device;
                    break;
                }
            }
        }
        if (selected == null) return error("device_not_found");

        final Device device = selected;
        final boolean[] accepted = new boolean[1];
        CountDownLatch latch = new CountDownLatch(1);
        new Handler(Looper.getMainLooper()).post(() -> {
            accepted[0] = DeviceActionExecutor.execute(getApplicationContext(), device,
                    "wake".equalsIgnoreCase(action)
                            ? AuthenticatedDeviceActionActivity.ACTION_WAKE
                            : AuthenticatedDeviceActionActivity.ACTION_SHUTDOWN);
            latch.countDown();
        });
        if (!latch.await(4, TimeUnit.SECONDS)) return error("execution_timeout");
        if (!accepted[0]) return error("action_not_configured");
        JsonObject response = new JsonObject();
        response.addProperty("ok", true);
        response.addProperty("accepted", true);
        response.addProperty("action", action.toLowerCase());
        response.addProperty("deviceId", device.id);
        response.addProperty("device", device.name);
        response.addProperty("stateConfirmed", false);
        response.addProperty("message", "Command accepted; device power state is not yet confirmed.");
        return response;
    }


    /**
     * Normalize voice-bridge device names before matching. AIUI may pass a
     * percent-encoded UTF-8 name (sometimes double encoded), while the local
     * device catalog stores readable Unicode. Decode a bounded number of
     * times and normalize whitespace/Unicode without changing stored names.
     */
    private static String normalizeDeviceLookupName(String value) {
        if (value == null) return "";
        String normalized = value.trim().replaceAll("%\\s+", "%");
        // AIUI/firmware sometimes mixes Latin hex digits with visually similar
        // Cyrillic characters inside percent escapes (for example %D0%BА).
        StringBuilder repaired = new StringBuilder(normalized.length());
        for (int i = 0; i < normalized.length(); i++) {
            char ch = normalized.charAt(i);
            boolean inEscape = (i > 0 && normalized.charAt(i - 1) == '%')
                    || (i > 1 && normalized.charAt(i - 2) == '%');
            if (inEscape) {
                switch (ch) {
                    case 'А': ch = 'A'; break;
                    case 'В': ch = 'B'; break;
                    case 'С': ch = 'C'; break;
                    case 'Е': ch = 'E'; break;
                    case 'Н': ch = 'H'; break;
                    case 'К': ch = 'K'; break;
                    case 'М': ch = 'M'; break;
                    case 'О': ch = '0'; break;
                    case 'Р': ch = 'P'; break;
                    case 'Т': ch = 'T'; break;
                    case 'Х': ch = 'X'; break;
                    default: break;
                }
            }
            repaired.append(ch);
        }
        normalized = repaired.toString().replaceAll("%(?![0-9A-Fa-f]{2})", "");
        for (int i = 0; i < 3 && normalized.indexOf('%') >= 0; i++) {
            try {
                String decoded = URLDecoder.decode(normalized, "UTF-8");
                if (decoded.equals(normalized)) break;
                normalized = decoded.trim();
            } catch (Exception ignored) {
                break;
            }
        }
        normalized = java.text.Normalizer.normalize(normalized, java.text.Normalizer.Form.NFKC);
        normalized = normalized.replaceAll("[\\s_-]+", "").toLowerCase(java.util.Locale.ROOT);
        // Voice transcription commonly hears the brand-like device label as
        // "студия локал", while the saved profile may say "студио локал".
        return normalized.replace("студиялокал", "studiolocal")
                .replace("студиолокал", "studiolocal");
    }

    private static String queryParameter(String target, String name) throws Exception {
        int start = target.indexOf('?');
        if (start < 0) return null;
        for (String part : target.substring(start + 1).split("&")) {
            String[] pair = part.split("=", 2);
            if (pair.length == 2 && name.equals(pair[0])) return URLDecoder.decode(pair[1], "UTF-8");
        }
        return null;
    }

    private static JsonObject error(String code) {
        JsonObject response = new JsonObject();
        response.addProperty("ok", false);
        response.addProperty("error", code);
        return response;
    }

    private static void writeResponse(OutputStream output, int status, JsonObject body) throws Exception {
        byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
        String reason = status == 200 ? "OK" : status == 401 ? "Unauthorized" :
                status == 403 ? "Forbidden" : status == 404 ? "Not Found" :
                status == 413 ? "Payload Too Large" : status == 503 ? "Service Unavailable" :
                "Bad Request";
        String headers = "HTTP/1.1 " + status + " " + reason + "\r\n" +
                "Content-Type: application/json; charset=utf-8\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Access-Control-Allow-Methods: GET, POST, PUT, OPTIONS\r\n" +
                "Access-Control-Allow-Headers: Accept, Content-Type, X-Revision-Token\r\n" +
                "Access-Control-Max-Age: 600\r\n" +
                "Vary: Origin\r\n" +
                "Content-Length: " + bytes.length + "\r\n" +
                "Connection: close\r\n\r\n";
        output.write(headers.getBytes(StandardCharsets.US_ASCII));
        output.write(bytes);
        output.flush();
    }
}

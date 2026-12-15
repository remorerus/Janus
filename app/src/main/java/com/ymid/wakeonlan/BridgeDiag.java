package com.ymid.wakeonlan;

import android.Manifest;
import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.location.LocationManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Build;
import android.os.Process;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;

/**
 * Diagnostic journal for the local channel. It is independent of the WebSocket server,
 * survives process death (file in internal storage) and can be read without starting
 * RevisionWidgetRuntimeService.
 *
 * Levels it helps to separate: process (PROCESS_START, pid), service (SERVICE_*),
 * WebSocket (WS_*, TCP_PROBE_*, WS_HANDSHAKE_PROBE) and widget client (WS_CLIENT_OPEN
 * with handshake headers). It records facts only; it draws no conclusions.
 */
public final class BridgeDiag {
    public static final int PORT = 38763;
    /** Header that marks the journal's own handshake probe; the server must not treat it as a client. */
    public static final String PROBE_HEADER = "X-RBL-Probe";

    private static final String TAG = "RBL-DIAG";
    private static final String LOG_NAME = "bridge-diag.log";
    private static final long MAX_BYTES = 512 * 1024;      // two files: .log and .log.1
    private static final long HB_MS = 5000;
    private static final long GAP_MS = 12000;
    private static final int PERIODIC_TICKS = 12;           // about 60 s

    private static final DateTimeFormatter FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(ZoneId.systemDefault());
    // Events that are rare and decisive: flushed to disk with fsync.
    // (write() alone already survives process death; fsync only adds protection against power loss.)
    private static final Set<String> SYNC_EVENTS = new HashSet<>(Arrays.asList(
            "PROCESS_START", "PREVIOUS_PROCESS_EXIT", "SERVICE_DESTROY", "TASK_REMOVED",
            "SCREEN_OFF", "HEARTBEAT_GAP", "WIFI_TOGGLE_BEGIN", "WIFI_TOGGLE_RESULT",
            "RADIO_SYSTEM_EVENT", "DEFAULT_NETWORK_LOST", "APP_TRIM_MEMORY", "APP_LOW_MEMORY"));

    private static final Object LOCK = new Object();
    private static final AtomicBoolean INITED = new AtomicBoolean();
    private static final AtomicBoolean BEATING = new AtomicBoolean();
    private static final AtomicBoolean OBSERVERS_REGISTERED = new AtomicBoolean();

    private static volatile Context appCtx;
    private static volatile File file;
    private static volatile boolean serviceAlive;
    private static volatile BroadcastReceiver systemReceiver;
    private static volatile ConnectivityManager systemConnectivityManager;
    private static volatile ConnectivityManager.NetworkCallback systemNetworkCallback;
    private static volatile HandlerThread heartbeatThread;
    private static volatile Handler heartbeatHandler;
    private static final Runnable heartbeatRunnable = new Runnable() {
        @Override public void run() {
            if (!BEATING.get()) return;
            try { tick(); }
            catch (Throwable t) { log("HEARTBEAT_ERROR", String.valueOf(t)); }
            Handler handler = heartbeatHandler;
            if (BEATING.get() && handler != null) handler.postDelayed(this, HB_MS);
        }
    };

    // Heartbeat state: touched only from the heartbeat thread.
    private static long lastEl = -1;
    private static long lastUp = -1;
    private static int tickN;
    private static String lastState = "";

    private BridgeDiag() {}

    /** Idempotent. Called from Application.onCreate; other entry points may call it too. */
    public static void init(Context ctx) {
        if (!INITED.compareAndSet(false, true)) return;
        appCtx = ctx.getApplicationContext();
        file = new File(appCtx.getFilesDir(), LOG_NAME);
        logPreviousProcessExit(appCtx);
        log("PROCESS_START", "pid=" + Process.myPid()
                + " procStartEl=" + Process.getStartElapsedRealtime()
                + " api=" + Build.VERSION.SDK_INT
                + " targetSdk=" + appCtx.getApplicationInfo().targetSdkVersion
                + " prevLast=[" + lastLine(appCtx) + "]");
    }

    /**
     * Read Android's historical exit record for this package before starting a new
     * process session. On Android 11+ this can distinguish crash, ANR, low-memory kill,
     * user stop, excessive resource use, dependency death, and other system reasons.
     */
    private static void logPreviousProcessExit(Context context) {
        if (Build.VERSION.SDK_INT < 30) {
            log("PROCESS_EXIT_REASON_UNAVAILABLE", "api=" + Build.VERSION.SDK_INT
                    + " requiresApi=30");
            return;
        }
        try {
            ActivityManager am = (ActivityManager)
                    context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) {
                log("PROCESS_EXIT_HISTORY_ERROR", "ActivityManager unavailable");
                return;
            }
            List<ApplicationExitInfo> exits = am.getHistoricalProcessExitReasons(
                    context.getPackageName(), 0, 8);
            if (exits == null || exits.isEmpty()) {
                log("PROCESS_EXIT_HISTORY", "count=0");
                return;
            }
            android.content.SharedPreferences prefs = context.getSharedPreferences(
                    "bridge_diag_meta", Context.MODE_PRIVATE);
            long lastLoggedTimestamp = prefs.getLong("last_exit_timestamp", 0L);
            long newestLogged = lastLoggedTimestamp;
            int logged = 0;
            for (ApplicationExitInfo info : exits) {
                if (info == null || info.getTimestamp() <= lastLoggedTimestamp) continue;
                String description = info.getDescription();
                if (description == null) description = "";
                description = description.replace('\n', ' ').replace('\r', ' ');
                if (description.length() > 240) description = description.substring(0, 240);
                log("PREVIOUS_PROCESS_EXIT",
                        "pid=" + info.getPid()
                        + " process=" + info.getProcessName()
                        + " reason=" + exitReasonName(info.getReason())
                        + " reasonCode=" + info.getReason()
                        + " status=" + info.getStatus()
                        + " importance=" + info.getImportance()
                        + " pssKb=" + info.getPss()
                        + " rssKb=" + info.getRss()
                        + " timestamp=" + info.getTimestamp()
                        + " description=[" + description + "]");
                newestLogged = Math.max(newestLogged, info.getTimestamp());
                logged++;
            }
            if (logged == 0) {
                log("PROCESS_EXIT_HISTORY", "count=" + exits.size()
                        + " noNewExitRecords=true");
            }
            if (newestLogged > lastLoggedTimestamp) {
                prefs.edit().putLong("last_exit_timestamp", newestLogged).apply();
            }
        } catch (Throwable t) {
            log("PROCESS_EXIT_HISTORY_ERROR", t.getClass().getSimpleName()
                    + " " + String.valueOf(t.getMessage()));
        }
    }

    private static String exitReasonName(int reason) {
        switch (reason) {
            case ApplicationExitInfo.REASON_UNKNOWN: return "UNKNOWN";
            case ApplicationExitInfo.REASON_EXIT_SELF: return "EXIT_SELF";
            case ApplicationExitInfo.REASON_SIGNALED: return "SIGNALED";
            case ApplicationExitInfo.REASON_LOW_MEMORY: return "LOW_MEMORY";
            case ApplicationExitInfo.REASON_CRASH: return "CRASH";
            case ApplicationExitInfo.REASON_CRASH_NATIVE: return "CRASH_NATIVE";
            case ApplicationExitInfo.REASON_ANR: return "ANR";
            case ApplicationExitInfo.REASON_INITIALIZATION_FAILURE: return "INITIALIZATION_FAILURE";
            case ApplicationExitInfo.REASON_PERMISSION_CHANGE: return "PERMISSION_CHANGE";
            case ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE: return "EXCESSIVE_RESOURCE_USAGE";
            case ApplicationExitInfo.REASON_USER_REQUESTED: return "USER_REQUESTED";
            case ApplicationExitInfo.REASON_USER_STOPPED: return "USER_STOPPED";
            case ApplicationExitInfo.REASON_DEPENDENCY_DIED: return "DEPENDENCY_DIED";
            case ApplicationExitInfo.REASON_OTHER: return "OTHER";
            case ApplicationExitInfo.REASON_FREEZER: return "FREEZER";
            case ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE: return "PACKAGE_STATE_CHANGE";
            case ApplicationExitInfo.REASON_PACKAGE_UPDATED: return "PACKAGE_UPDATED";
            default: return "UNRECOGNIZED";
        }
    }

    /**
     * Process-lifetime observers keep collecting radio and network transitions even
     * when the foreground service is being restarted. No SSID, BSSID, or location is read.
     */
    public static void registerSystemObservers(Context context) {
        if (!OBSERVERS_REGISTERED.compareAndSet(false, true)) return;
        final Context c = context.getApplicationContext();
        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction(WifiManager.WIFI_STATE_CHANGED_ACTION);
            filter.addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION);
            filter.addAction(Intent.ACTION_AIRPLANE_MODE_CHANGED);
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override public void onReceive(Context ignored, Intent intent) {
                    if (intent == null) return;
                    String action = intent.getAction();
                    String detail = "action=" + action;
                    if (WifiManager.WIFI_STATE_CHANGED_ACTION.equals(action)) {
                        int state = intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, -1);
                        int previous = intent.getIntExtra(
                                WifiManager.EXTRA_PREVIOUS_WIFI_STATE, -1);
                        detail += " wifiState=" + wifiStateName(state)
                                + " previousWifiState=" + wifiStateName(previous);
                    } else if (Intent.ACTION_AIRPLANE_MODE_CHANGED.equals(action)) {
                        int airplane = Settings.Global.getInt(c.getContentResolver(),
                                Settings.Global.AIRPLANE_MODE_ON, 0);
                        detail += " airplaneMode=" + (airplane == 1);
                    }
                    JSONObject snapshot = environmentSnapshot(c);
                    log("RADIO_SYSTEM_EVENT", detail + " snapshot=" + snapshot.toString());
                }
            };
            systemReceiver = receiver;
            c.registerReceiver(receiver, filter);
        } catch (Throwable t) {
            log("RADIO_OBSERVER_ERROR", t.getClass().getSimpleName());
        }

        try {
            ConnectivityManager cm = (ConnectivityManager)
                    c.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                ConnectivityManager.NetworkCallback callback = new ConnectivityManager.NetworkCallback() {
                    @Override public void onAvailable(Network network) {
                        log("DEFAULT_NETWORK_AVAILABLE", networkSummary(c, network));
                    }
                    @Override public void onLost(Network network) {
                        log("DEFAULT_NETWORK_LOST", "networkChanged=true");
                    }
                    @Override public void onCapabilitiesChanged(
                            Network network, NetworkCapabilities caps) {
                        log("DEFAULT_NETWORK_CAPABILITIES", capabilitiesSummary(caps));
                    }
                };
                systemConnectivityManager = cm;
                systemNetworkCallback = callback;
                cm.registerDefaultNetworkCallback(callback);
            }
        } catch (Throwable t) {
            log("NETWORK_OBSERVER_ERROR", t.getClass().getSimpleName());
        }
    }

    public static void unregisterSystemObservers() {
        Context c = appCtx;
        BroadcastReceiver receiver = systemReceiver;
        systemReceiver = null;
        if (c != null && receiver != null) {
            try { c.unregisterReceiver(receiver); } catch (RuntimeException ignored) { }
        }
        ConnectivityManager manager = systemConnectivityManager;
        ConnectivityManager.NetworkCallback callback = systemNetworkCallback;
        systemConnectivityManager = null;
        systemNetworkCallback = null;
        if (manager != null && callback != null) {
            try { manager.unregisterNetworkCallback(callback); } catch (RuntimeException ignored) { }
        }
        OBSERVERS_REGISTERED.set(false);
    }

    private static String wifiStateName(int state) {
        switch (state) {
            case WifiManager.WIFI_STATE_DISABLING: return "DISABLING";
            case WifiManager.WIFI_STATE_DISABLED: return "DISABLED";
            case WifiManager.WIFI_STATE_ENABLING: return "ENABLING";
            case WifiManager.WIFI_STATE_ENABLED: return "ENABLED";
            case WifiManager.WIFI_STATE_UNKNOWN: return "UNKNOWN";
            default: return "UNAVAILABLE(" + state + ")";
        }
    }

    private static String networkSummary(Context context, Network network) {
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    context.getSystemService(Context.CONNECTIVITY_SERVICE);
            NetworkCapabilities caps = cm == null ? null : cm.getNetworkCapabilities(network);
            return capabilitiesSummary(caps);
        } catch (Throwable t) {
            return "capabilitiesError=" + t.getClass().getSimpleName();
        }
    }

    private static String capabilitiesSummary(NetworkCapabilities caps) {
        if (caps == null) return "capabilities=unavailable";
        return "wifi=" + caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                + " cellular=" + caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                + " ethernet=" + caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                + " vpn=" + caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                + " internet=" + caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                + " validated=" + caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
    }

    /** RevisionWidgetRuntimeService reports its state; the process-wide heartbeat mirrors it. */
    public static void setServiceAlive(boolean alive) {
        serviceAlive = alive;
    }

    public static boolean isServiceAlive() {
        return serviceAlive;
    }

    public static void log(String event, String detail) {
        String line = FMT.format(Instant.now())
                + " pid=" + Process.myPid()
                + " el=" + SystemClock.elapsedRealtime()
                + " up=" + SystemClock.uptimeMillis()
                + " " + event + " " + detail;
        Log.i(TAG, line);
        synchronized (LOCK) {
            if (file == null) return;
            try {
                if (file.length() > MAX_BYTES) rotate();
                try (FileOutputStream fos = new FileOutputStream(file, true)) {
                    fos.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                    if (SYNC_EVENTS.contains(event)) fos.getFD().sync();
                }
            } catch (IOException e) {
                Log.w(TAG, "diag write failed", e);
            }
        }
    }

    private static void rotate() {
        File old = new File(file.getPath() + ".1");
        if (old.exists() && !old.delete()) Log.w(TAG, "rotate: delete .1 failed");
        if (!file.renameTo(old)) {
            Log.w(TAG, "rotate: rename failed, truncating");
            try (FileOutputStream t = new FileOutputStream(file, false)) {
                // truncated
            } catch (IOException e) {
                Log.w(TAG, "rotate: truncate failed", e);
            }
        }
    }

    // ---------- port checks ----------

    /** Does the port accept a TCP connection? Returns connect time in ms, or -1. Proves nothing about the WebSocket layer. */
    public static long probeTcp(int timeoutMs) {
        long t0 = SystemClock.elapsedRealtime();
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", PORT), timeoutMs);
            return SystemClock.elapsedRealtime() - t0;
        } catch (IOException e) {
            return -1;
        }
    }

    /**
     * Does the WebSocket layer answer the opening handshake? Sent without the lab token
     * and with PROBE_HEADER, so the server recognises and ignores it.
     * Returns the first response line (expected "HTTP/1.1 101 ...") or the failure reason.
     */
    public static String probeHandshake(int timeoutMs) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", PORT), timeoutMs);
            s.setSoTimeout(timeoutMs);
            String req = "GET /bridge HTTP/1.1\r\n"
                    + "Host: 127.0.0.1:" + PORT + "\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
                    + "Sec-WebSocket-Version: 13\r\n"
                    + PROBE_HEADER + ": 1\r\n\r\n";
            OutputStream o = s.getOutputStream();
            o.write(req.getBytes(StandardCharsets.US_ASCII));
            o.flush();
            BufferedReader r = new BufferedReader(
                    new InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII));
            String line = r.readLine();
            return line == null ? "EOF" : line;
        } catch (IOException e) {
            return "ERR " + e.getClass().getSimpleName() + ":" + e.getMessage();
        }
    }

    // ---------- heartbeat (process-wide, does not depend on the service being alive) ----------

    public static synchronized void startHeartbeat() {
        if (!BEATING.compareAndSet(false, true)) return;
        HandlerThread thread = new HandlerThread("rbl-heartbeat");
        thread.start();
        heartbeatThread = thread;
        Handler handler = new Handler(thread.getLooper());
        heartbeatHandler = handler;
        handler.post(heartbeatRunnable);
    }

    public static synchronized void stopHeartbeat() {
        BEATING.set(false);
        Handler handler = heartbeatHandler;
        heartbeatHandler = null;
        if (handler != null) handler.removeCallbacksAndMessages(null);
        HandlerThread thread = heartbeatThread;
        heartbeatThread = null;
        if (thread != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR2) thread.quitSafely();
            else thread.quit();
        }
        lastEl = -1L;
        lastUp = -1L;
        tickN = 0;
        lastState = "";
    }

    private static void tick() {
        long el = SystemClock.elapsedRealtime();
        long up = SystemClock.uptimeMillis();
        if (lastEl > 0 && el - lastEl > GAP_MS) {
            // Facts only. upDelta much smaller than elDelta: the system was suspended.
            // upDelta close to elDelta: the system was awake but this thread did not run.
            log("HEARTBEAT_GAP", "expectedMs=" + HB_MS + " elDelta=" + (el - lastEl)
                    + " upDelta=" + (up - lastUp) + " deepSleepMs~=" + ((el - lastEl) - (up - lastUp))
                    + " svc=" + serviceAlive);
        }
        lastEl = el;
        lastUp = up;

        long ms = probeTcp(500);
        JSONObject snapshot = environmentSnapshot(appCtx);
        try {
            snapshot.put("tcpPortAccepting", ms >= 0);
            snapshot.put("tcpConnectMs", ms);
        } catch (Exception ignored) {}
        String state = snapshot.toString();
        boolean periodic = (++tickN % PERIODIC_TICKS) == 0;
        if (periodic || !state.equals(lastState)) {
            log(ms >= 0 ? "TCP_PROBE_OK" : "TCP_PROBE_FAILED",
                    "connectMs=" + ms + " snapshot=" + state);
            lastState = state;
        }
        if (periodic && ms >= 0) log("WS_HANDSHAKE_PROBE", probeHandshake(1000));
    }

    /**
     * A privacy-safe environment snapshot. It records permission and service state only:
     * no coordinates, location history, Wi-Fi SSID, BSSID, or network password are read.
     */
    public static JSONObject environmentSnapshot(Context context) {
        Context c = context.getApplicationContext();
        JSONObject state = new JSONObject();
        try {
            state.put("serviceAlive", serviceAlive);
            state.put("apiLevel", Build.VERSION.SDK_INT);
            state.put("androidRelease", Build.VERSION.RELEASE);
            state.put("deviceManufacturer", Build.MANUFACTURER);
            state.put("deviceModel", Build.MODEL);
            state.put("processExitHistorySupported", Build.VERSION.SDK_INT >= 30);
            boolean fineGranted = c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                    == PackageManager.PERMISSION_GRANTED;
            boolean coarseGranted = c.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                    == PackageManager.PERMISSION_GRANTED;
            state.put("locationFinePermissionGranted", fineGranted);
            state.put("locationCoarsePermissionGranted", coarseGranted);
            Boolean locationEnabled = readLocationSwitch(c);
            state.put("locationSystemEnabled",
                    locationEnabled == null ? JSONObject.NULL : locationEnabled);

            Boolean wifiEnabled = readWifiEnabled(c);
            Boolean wifiConnected = readWifiConnected(c);
            state.put("wifiEnabled", wifiEnabled == null ? JSONObject.NULL : wifiEnabled);
            state.put("wifiConnected", wifiConnected == null ? JSONObject.NULL : wifiConnected);

            // Explicit privacy markers make the scope of this diagnostic data unambiguous.
            state.put("coordinatesRecorded", false);
            state.put("locationHistoryRecorded", false);
            state.put("wifiSsidRecorded", false);
            state.put("wifiStatePermissionGranted",
                    c.checkSelfPermission(Manifest.permission.ACCESS_WIFI_STATE)
                            == PackageManager.PERMISSION_GRANTED);
            state.put("wifiChangePermissionGranted",
                    c.checkSelfPermission(Manifest.permission.CHANGE_WIFI_STATE)
                            == PackageManager.PERMISSION_GRANTED);

            try {
                PowerManager power = (PowerManager)
                        c.getSystemService(Context.POWER_SERVICE);
                if (power != null) {
                    state.put("powerSaveMode", power.isPowerSaveMode());
                    state.put("deviceIdleMode", Build.VERSION.SDK_INT >= 23
                            ? power.isDeviceIdleMode() : JSONObject.NULL);
                    state.put("interactive", power.isInteractive());
                }
            } catch (Exception e) {
                state.put("powerStateError", e.getClass().getSimpleName());
            }
            try {
                ActivityManager am = (ActivityManager)
                        c.getSystemService(Context.ACTIVITY_SERVICE);
                if (am != null && Build.VERSION.SDK_INT >= 28) {
                    state.put("appBackgroundRestricted", am.isBackgroundRestricted());
                }
                if (am != null && Build.VERSION.SDK_INT >= 30) {
                    state.put("lowMemoryKillReportSupported",
                            am.isLowMemoryKillReportSupported());
                }
                ActivityManager.RunningAppProcessInfo processInfo =
                        new ActivityManager.RunningAppProcessInfo();
                ActivityManager.getMyMemoryState(processInfo);
                state.put("processImportance", processInfo.importance);
                state.put("processImportanceReasonCode", processInfo.importanceReasonCode);
            } catch (Exception e) {
                state.put("processStateError", e.getClass().getSimpleName());
            }
        } catch (Exception e) {
            try { state.put("snapshotError", e.getClass().getSimpleName()); }
            catch (Exception ignored) {}
        }
        return state;
    }

    private static Boolean readLocationSwitch(Context c) {
        try {
            if (Build.VERSION.SDK_INT >= 28) {
                LocationManager location = (LocationManager)
                        c.getSystemService(Context.LOCATION_SERVICE);
                return location == null ? null : location.isLocationEnabled();
            }
            return Settings.Secure.getInt(c.getContentResolver(),
                    Settings.Secure.LOCATION_MODE, Settings.Secure.LOCATION_MODE_OFF)
                    != Settings.Secure.LOCATION_MODE_OFF;
        } catch (Exception e) {
            return null;
        }
    }

    private static Boolean readWifiEnabled(Context c) {
        try {
            WifiManager wifi = (WifiManager) c.getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            return wifi == null ? null : wifi.isWifiEnabled();
        } catch (Exception e) {
            return null;
        }
    }

    private static Boolean readWifiConnected(Context c) {
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    c.getSystemService(Context.CONNECTIVITY_SERVICE);
            Network active = cm == null ? null : cm.getActiveNetwork();
            NetworkCapabilities caps = active == null || cm == null
                    ? null : cm.getNetworkCapabilities(active);
            return caps == null ? false : caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Store the complete status response for diagnosis, but redact the actual Wi-Fi network
     * name. The separate ssidAvailable flag is retained because it is diagnostically useful.
     */
    public static void logStatusSnapshot(JSONObject response) {
        try {
            JSONObject safe = new JSONObject(response.toString());
            JSONObject wifi = safe.optJSONObject("wifi");
            if (wifi != null) {
                wifi.put("ssid", "");
                wifi.put("ssidValueRecorded", false);
            }
            log("STATUS_SNAPSHOT", "response=" + safe.toString());
        } catch (Exception e) {
            log("STATUS_SNAPSHOT_ERROR", e.getClass().getSimpleName());
        }
    }

    // ---------- screen events (auxiliary; not proof of sleep or wake of the glasses) ----------

    public static BroadcastReceiver registerScreen(Context ctx) {
        BroadcastReceiver r = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                String a = i == null ? null : i.getAction();
                if (Intent.ACTION_SCREEN_OFF.equals(a)) log("SCREEN_OFF", "");
                else if (Intent.ACTION_SCREEN_ON.equals(a)) log("SCREEN_ON", "");
            }
        };
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_SCREEN_ON);
        ctx.registerReceiver(r, f);
        return r;
    }

    // ---------- reading: needs no init() and never starts the service ----------

    public static String readTail(Context ctx, int maxChars) {
        File dir = ctx.getApplicationContext().getFilesDir();
        File cur = new File(dir, LOG_NAME);
        File old = new File(dir, LOG_NAME + ".1");
        String s;
        synchronized (LOCK) {
            s = tail(old, maxChars) + tail(cur, maxChars);
        }
        if (s.isEmpty()) return "";
        return s.length() <= maxChars ? s : s.substring(s.length() - maxChars);
    }

    private static String tail(File f, int max) {
        if (!f.exists()) return "";
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
            long start = Math.max(0, r.length() - max);
            r.seek(start);
            byte[] b = new byte[(int) (r.length() - start)];
            r.readFully(b);
            return new String(b, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    private static String lastLine(Context ctx) {
        String[] lines = readTail(ctx, 4000).split("\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            if (!lines[i].trim().isEmpty()) return lines[i];
        }
        return "none";
    }
}

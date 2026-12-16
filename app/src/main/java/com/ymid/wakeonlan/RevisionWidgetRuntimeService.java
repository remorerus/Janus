package com.ymid.wakeonlan;

import com.ymid.wakeonlan.ping.Ping;

import android.Manifest;
import android.content.pm.PackageManager;
import android.net.wifi.WifiConfiguration;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.RouteInfo;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import org.java_websocket.WebSocket;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.server.WebSocketServer;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import android.net.Uri;
import java.net.Socket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

public final class RevisionWidgetRuntimeService extends Service {
    public static final String ACTION_START = "com.ymid.wakeonlan.WIDGET_RUNTIME.START";
    public static final String ACTION_STOP = "com.ymid.wakeonlan.WIDGET_RUNTIME.STOP";
    public static final String ACTION_WIDGET_MODE_CHANGED = "com.ymid.wakeonlan.WIDGET_RUNTIME.MODE_CHANGED";
    public static final String EXTRA_WIDGET_MODE_ENABLED = "enabled";
    public static final String LAB_TOKEN = "revision-lab-only";
    private static final int WS_PORT = 38765;
    private static final int HTTP_PORT = 38764;
    private static final String CHANNEL = "revision_bridge_lab";
    private WebSocketServer server;
    private volatile ServerSocket httpServerSocket;
    private volatile Thread httpServerThread;
    private final ExecutorService httpWorkers = Executors.newFixedThreadPool(3);
    private final ScheduledExecutorService widgetPushExecutor = Executors.newScheduledThreadPool(3);
    private WidgetDeviceMonitor widgetDeviceMonitor;
    private MirrorProviderClient mirrorProviderClient;
    private final ConcurrentHashMap<WebSocket, ScheduledFuture<?>> widgetSubscriptions = new ConcurrentHashMap<>();
    private final AtomicBoolean gatewayPingRunning = new AtomicBoolean(false);
    private volatile Thread gatewayPingThread;
    private volatile String gatewayPingAddress = "";
    private volatile String gatewayPingState = "unavailable";
    private volatile Long gatewayPingMs;
    private volatile long gatewayPingMeasuredAtMs;
    private BroadcastReceiver screenReceiver;
    private final Handler recoveryHandler = new Handler(Looper.getMainLooper());
    private final Binder widgetModeLease = new Binder();
    private static final long[] RESTART_DELAYS_MS = {1000L, 2000L, 5000L, 10000L, 30000L};
    private static final long[] MIRROR_RETRY_DELAYS_MS = {1000L, 2000L, 5000L, 10000L, 30000L};
    private final Object mirrorOperationLock = new Object();
    private final AtomicBoolean mirrorCallInFlight = new AtomicBoolean(false);
    private final AtomicBoolean mirrorStopRequestedAfterStart = new AtomicBoolean(false);
    private final AtomicBoolean mirrorStopInFlight = new AtomicBoolean(false);
    private final AtomicBoolean mirrorStartRequestedAfterStop = new AtomicBoolean(false);
    private volatile boolean mirrorMonitoringRequested;
    private volatile boolean mirrorMonitoringReady;
    private volatile boolean mirrorMonitoringStopped = true;
    private volatile boolean mirrorLeaseMayExist;
    private volatile boolean widgetClientsEnabled;
    private final Runnable enableWidgetClientsRunnable = this::maybeEnableWidgetClients;
    private volatile int mirrorRetryAttempt;
    private final Runnable mirrorRetryRunnable = this::requestMirrorMonitoringStart;
    private final Runnable restartServerRunnable = this::startServer;
    private static final long WATCHDOG_INTERVAL_MS = 15000L;
    private final Runnable watchdogRunnable = new Runnable() {
        @Override public void run() {
            if (destroyed) return;
            boolean recover;
            synchronized (RevisionWidgetRuntimeService.this) {
                // A bind attempt that never reaches onStart must not block recovery forever.
                if (serverStarting && System.currentTimeMillis() - serverStartAt > 10000L) {
                    Log.w("REVisionWidgetRuntime", "WebSocket start timed out; clearing stale start state");
                    serverStarting = false;
                    listening = false;
                }
                recover = !serverStarting && (server == null || !listening);
            }
            if (recover) {
                Log.w("REVisionWidgetRuntime", "Watchdog detected an incomplete WebSocket start; recovering");
                startServer();
            }
            if (httpServerThread == null || !httpServerThread.isAlive()) startHttpServer();
            if (!destroyed) recoveryHandler.postDelayed(this, WATCHDOG_INTERVAL_MS);
        }
    };
    private volatile long startedAt;
    private volatile long serverStartAt;
    private volatile boolean listening;
    private volatile boolean serverStarting;
    private volatile boolean destroyed;
    private volatile boolean subsystemStarted;
    private volatile int recoveryAttempt;
    private volatile long lastPreHandshakeErrLog;

    @Override public void onCreate() {
        super.onCreate();
        BridgeDiag.init(this);
        mirrorProviderClient = new MirrorProviderClient(this);
        createChannel();
        Notification n = new androidx.core.app.NotificationCompat.Builder(this, CHANNEL)
                .setContentTitle("RE:Vision · виджеты")
                .setContentText("Подготовка подсистемы виджетов")
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .build();
        startForeground(WS_PORT, n);
        BridgeDiag.log("SERVICE_CREATE", "waitingForExplicitWidgetModeCommand=true");
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        BridgeDiag.log("SERVICE_START_INTENT", "action=" + action + " flags=" + flags
                + " startId=" + startId + " active=" + subsystemStarted);
        if (ACTION_STOP.equals(action)) {
            pauseWidgetSubsystem();
            return START_STICKY;
        }
        if (action == null) {
            // Restore the last requested mode after Android recreates this foreground service.
            boolean wasEnabled = getSharedPreferences("revision_widget_mode", MODE_PRIVATE)
                    .getBoolean("enabled", false);
            if (wasEnabled) startWidgetSubsystem();
            else startControlPlane();
            return START_STICKY;
        }
        if (!ACTION_START.equals(action)) {
            BridgeDiag.log("SERVICE_START_REJECTED", "unknown action=" + action);
            stopSelfResult(startId);
            return START_NOT_STICKY;
        }
        try {
            startWidgetSubsystem();
            if (widgetDeviceMonitor != null) widgetDeviceMonitor.refreshNow();
        } catch (Throwable failure) {
            BridgeDiag.log("WIDGET_MODE_START_FAILED", failure.getClass().getSimpleName()
                    + ":" + String.valueOf(failure.getMessage()));
            stopSelfResult(startId);
        }
        return START_STICKY;
    }

    private synchronized void startControlPlane() {
        destroyed = false;
        startServer();
        startHttpServer();
    }

    /**
     * Keep the tiny local control channel alive so persistent AIX widgets can
     * resume without relying on another onAttach() callback. All polling,
     * monitoring, subscriptions, observers and periodic pushes are stopped.
     */
    private synchronized void pauseWidgetSubsystem() {
        startControlPlane();
        // Broadcast OFF even when monitoring is already idle so the RE:Vision-owned
        // HUD always removes its overlay and releases its socket/reconnect callbacks.
        sendWidgetModeChanged(false);
        if (!subsystemStarted) {
            widgetClientsEnabled = false;
            BridgeDiag.log("WIDGET_MODE_PAUSED", "already idle; HUD stopped; control channel retained");
            return;
        }

        notifyWidgetClientsDisabled();
        widgetClientsEnabled = false;
        for (ScheduledFuture<?> task : widgetSubscriptions.values()) {
            if (task != null) task.cancel(false);
        }
        widgetSubscriptions.clear();

        recoveryHandler.removeCallbacks(watchdogRunnable);
        recoveryHandler.removeCallbacks(enableWidgetClientsRunnable);
        recoveryHandler.removeCallbacks(mirrorRetryRunnable);
        recoveryHandler.removeCallbacks(restartServerRunnable);

        Thread gatewayProbe = gatewayPingThread;
        gatewayPingThread = null;
        if (gatewayProbe != null) gatewayProbe.interrupt();
        gatewayPingRunning.set(false);

        if (widgetDeviceMonitor != null) {
            widgetDeviceMonitor.stop();
            widgetDeviceMonitor = null;
        }
        requestMirrorMonitoringStop();

        if (screenReceiver != null) {
            try { unregisterReceiver(screenReceiver); } catch (RuntimeException ignored) {}
            screenReceiver = null;
        }
        BridgeDiag.setServiceAlive(false);
        BridgeDiag.stopHeartbeat();
        BridgeDiag.unregisterSystemObservers();

        subsystemStarted = false;
        mirrorMonitoringRequested = false;
        mirrorMonitoringReady = false;
        BridgeDiag.log("WIDGET_MODE_PAUSED",
                "monitoring=false ping=false subscriptions=0 observers=false controlChannel=true");
    }

    private synchronized void startWidgetSubsystem() {
        if (subsystemStarted) {
            requestMirrorMonitoringStart();
            if (widgetDeviceMonitor != null) widgetDeviceMonitor.refreshNow();
            BridgeDiag.log("WIDGET_MODE_START_IGNORED",
                    "already active; mirror reconnection requested without duplicate workers");
            return;
        }
        destroyed = false;
        startedAt = System.currentTimeMillis();
        mirrorMonitoringRequested = true;
        mirrorMonitoringReady = false;
        mirrorMonitoringStopped = false;
        mirrorRetryAttempt = 0;
        BridgeDiag.registerSystemObservers(this);
        BridgeDiag.startHeartbeat();
        BridgeDiag.setServiceAlive(true);
        try { screenReceiver = BridgeDiag.registerScreen(this); }
        catch (RuntimeException e) { BridgeDiag.log("SCREEN_RECEIVER_ERROR", String.valueOf(e)); }

        // The local widget transports must not wait for Janus' ContentProvider to
        // cold-start. Provider calls can block while Android creates the host process.
        // Start HTTP/WebSocket first; mirror acquisition runs on a dedicated thread.
        subsystemStarted = true;
        widgetDeviceMonitor = new WidgetDeviceMonitor(this, mirrorProviderClient);
        startServer();
        startHttpServer();
        recoveryHandler.removeCallbacks(watchdogRunnable);
        recoveryHandler.postDelayed(watchdogRunnable, WATCHDOG_INTERVAL_MS);
        BridgeDiag.log("WIDGET_MODE_ON", "HTTP=" + HTTP_PORT + " WS=" + WS_PORT
                + " deviceMirror=connecting clients=waiting_for_readiness");
        recoveryHandler.removeCallbacks(enableWidgetClientsRunnable);
        recoveryHandler.post(enableWidgetClientsRunnable);
        requestMirrorMonitoringStart();
    }

    private void requestMirrorMonitoringStart() {
        if (destroyed || !subsystemStarted || !mirrorMonitoringRequested) return;
        if (mirrorStopInFlight.get()) {
            mirrorStartRequestedAfterStop.set(true);
            return;
        }
        if (mirrorMonitoringReady || !mirrorCallInFlight.compareAndSet(false, true)) return;
        mirrorLeaseMayExist = true;
        mirrorMonitoringStopped = false;

        Thread attempt = new Thread(() -> {
            boolean accepted = false;
            String failureText = "";
            try {
                Bundle mode = new Bundle();
                mode.putBoolean("enabled", true);
                mode.putBinder("owner", widgetModeLease);
                Bundle result = mirrorProviderClient.call(
                        "set_widget_monitoring", null, mode, 12000L);
                accepted = result.getBoolean("ok", false)
                        && result.getBoolean("enabled", false);
                if (accepted) mirrorLeaseMayExist = true;
                else failureText = result.getString("error", "provider_rejected_or_empty_response");
            } catch (Throwable failure) {
                failureText = failure.getClass().getSimpleName() + ":"
                        + String.valueOf(failure.getMessage());
            }

            final boolean providerAccepted = accepted;
            final String providerFailure = failureText;
            recoveryHandler.post(() -> {
                mirrorCallInFlight.set(false);
                if (mirrorStopRequestedAfterStart.getAndSet(false)) {
                    mirrorLeaseMayExist = providerAccepted;
                    // A newer ON command may have arrived while the earlier OFF was waiting.
                    // Honor the latest requested state instead of stopping that new session.
                    if (!mirrorMonitoringRequested) {
                        if (!destroyed) {
                            requestMirrorMonitoringStop();
                        } else if (providerAccepted && mirrorProviderClient != null) {
                            Bundle off = new Bundle();
                            off.putBoolean("enabled", false);
                            mirrorProviderClient.sendNoWait("set_widget_monitoring", null, off);
                        }
                        return;
                    }
                }
                if (destroyed || !subsystemStarted || !mirrorMonitoringRequested) {
                    mirrorLeaseMayExist = providerAccepted;
                    if (providerAccepted && mirrorProviderClient != null) {
                        Bundle off = new Bundle();
                        off.putBoolean("enabled", false);
                        mirrorProviderClient.sendNoWait("set_widget_monitoring", null, off);
                    } else {
                        mirrorMonitoringStopped = true;
                    }
                    return;
                }
                if (providerAccepted) {
                    mirrorMonitoringReady = true;
                    mirrorRetryAttempt = 0;
                    if (widgetDeviceMonitor != null) {
                        widgetDeviceMonitor.start();
                        widgetDeviceMonitor.refreshNow();
                    }
                    BridgeDiag.log("DEVICE_MIRROR_MODE", "enabled=true accepted=true");
                    BridgeDiag.log("DEVICE_MIRROR_READY", "monitoring lease acquired");
                    maybeEnableWidgetClients();
                } else {
                    mirrorMonitoringReady = false;
                    BridgeDiag.log("DEVICE_MIRROR_MODE_ERROR", providerFailure);
                    scheduleMirrorRetry();
                }
            });
        }, "revision-lab-device-mirror-start");
        attempt.setDaemon(true);
        attempt.start();

        recoveryHandler.postDelayed(() -> {
            if (mirrorCallInFlight.get() && mirrorMonitoringRequested && !destroyed) {
                BridgeDiag.log("DEVICE_MIRROR_START_PENDING",
                        "isolated connector is waiting for Janus; RE:Vision Widget Runtime transports remain available");
            }
        }, 8000L);
    }

    private void scheduleMirrorRetry() {
        if (destroyed || !subsystemStarted || !mirrorMonitoringRequested) return;
        int index = Math.min(mirrorRetryAttempt, MIRROR_RETRY_DELAYS_MS.length - 1);
        long delay = MIRROR_RETRY_DELAYS_MS[index];
        mirrorRetryAttempt++;
        recoveryHandler.removeCallbacks(mirrorRetryRunnable);
        recoveryHandler.postDelayed(mirrorRetryRunnable, delay);
        BridgeDiag.log("DEVICE_MIRROR_RETRY_SCHEDULED",
                "delayMs=" + delay + " attempt=" + mirrorRetryAttempt);
    }

    private void maybeEnableWidgetClients() {
        if (destroyed || !subsystemStarted || widgetClientsEnabled) return;
        boolean transportsReady = listening && httpServerSocket != null
                && httpServerSocket.isBound() && !httpServerSocket.isClosed();
        boolean sourceReady = mirrorMonitoringReady && widgetDeviceMonitor != null
                && widgetDeviceMonitor.isReady();
        if (transportsReady && sourceReady) {
            widgetClientsEnabled = true;
            sendWidgetModeChanged(true);
            notifyWidgetClientsEnabled();
            BridgeDiag.log("WIDGET_CLIENTS_ENABLED",
                    "HTTP=true WS=true deviceMirror=true snapshot=true");
            return;
        }
        recoveryHandler.removeCallbacks(enableWidgetClientsRunnable);
        recoveryHandler.postDelayed(enableWidgetClientsRunnable, 500L);
    }

    private void requestMirrorMonitoringStop() {
        mirrorMonitoringRequested = false;
        mirrorMonitoringReady = false;
        recoveryHandler.removeCallbacks(mirrorRetryRunnable);
        // Serialize OFF behind an in-flight ON call so a late start cannot re-enable monitoring.
        if (mirrorCallInFlight.get()) {
            mirrorStopRequestedAfterStart.set(true);
            mirrorMonitoringStopped = false;
            return;
        }
        if (!mirrorLeaseMayExist) {
            mirrorMonitoringStopped = true;
            return;
        }
        if (!mirrorStopInFlight.compareAndSet(false, true)) return;
        mirrorMonitoringStopped = false;
        Thread stop = new Thread(() -> {
            boolean confirmed = false;
            try {
                Bundle mode = new Bundle();
                mode.putBoolean("enabled", false);
                Bundle result = mirrorProviderClient.call(
                        "set_widget_monitoring", null, mode, 12000L);
                confirmed = result.getBoolean("ok", false)
                        && !result.getBoolean("enabled", true);
                BridgeDiag.log("DEVICE_MIRROR_MODE", "enabled=false accepted=" + confirmed);
            } catch (Throwable failure) {
                BridgeDiag.log("DEVICE_MIRROR_MODE_ERROR", "enabled=false type="
                        + failure.getClass().getSimpleName());
            } finally {
                mirrorMonitoringStopped = confirmed && !mirrorCallInFlight.get();
                mirrorLeaseMayExist = !mirrorMonitoringStopped;
                mirrorStopInFlight.set(false);
                if (mirrorStartRequestedAfterStop.getAndSet(false)
                        && mirrorMonitoringRequested && subsystemStarted && !destroyed) {
                    requestMirrorMonitoringStart();
                }
            }
        }, "revision-widget-device-mirror-stop");
        stop.setDaemon(true);
        stop.start();
    }

    private void sendWidgetModeChanged(boolean enabled) {
        widgetClientsEnabled = enabled;
        getSharedPreferences("revision_widget_mode", MODE_PRIVATE).edit()
                .putBoolean("enabled", enabled).apply();
        Intent changed = new Intent(ACTION_WIDGET_MODE_CHANGED);
        changed.setPackage(getPackageName());
        changed.putExtra(EXTRA_WIDGET_MODE_ENABLED, enabled);
        sendBroadcast(changed);
    }

    private void notifyWidgetClientsDisabled() {
        WebSocketServer current = server;
        if (current == null) return;
        JSONObject notice = new JSONObject();
        try {
            notice.put("type", "widget_mode");
            notice.put("enabled", false);
            notice.put("reason", "power_saving");
        } catch (Exception ignored) { }
        for (WebSocket connection : current.getConnections()) {
            if (connection == null || !connection.isOpen()
                    || !"client".equals(connection.getAttachment())) continue;
            try { connection.send(notice.toString()); }
            catch (RuntimeException ignored) { }
        }
    }

    private void notifyWidgetClientsEnabled() {
        WebSocketServer current = server;
        if (current == null) return;
        JSONObject notice = new JSONObject();
        try {
            notice.put("type", "widget_mode");
            notice.put("enabled", true);
        } catch (Exception ignored) { }
        for (WebSocket connection : current.getConnections()) {
            if (connection == null || !connection.isOpen()
                    || !"client".equals(connection.getAttachment())) continue;
            try { connection.send(notice.toString()); }
            catch (RuntimeException ignored) { }
        }
    }

    private synchronized void startServer() {
        if (destroyed || serverStarting) return;
        if (server != null) {
            if (listening) {
                listening = true;
                return;
            }
            WebSocketServer staleServer = server;
            server = null;
            listening = false;
            BridgeDiag.log("WS_STALE_CLOSE", "server object present but listening=false; replacing");
            try {
                staleServer.stop(500);
            } catch (Exception e) {
                Log.w("REVisionWidgetRuntime", "Unable to close stale WebSocket instance", e);
            }
        }
        recoveryHandler.removeCallbacks(restartServerRunnable);
        serverStarting = true;
        serverStartAt = System.currentTimeMillis();
        BridgeDiag.log("WS_STARTING", "recoveryAttempt=" + recoveryAttempt);
        try {
            WebSocketServer candidate = new WebSocketServer(
                    new InetSocketAddress(InetAddress.getByName("127.0.0.1"), WS_PORT)) {
                @Override public void onOpen(WebSocket conn, ClientHandshake handshake) {
                    // The journal's own probe is recognised first and never counted as a client.
                    if (handshake.hasFieldValue(BridgeDiag.PROBE_HEADER)) {
                        conn.setAttachment("probe");
                        BridgeDiag.log("WS_PROBE_OPEN", "journal probe, closing; not a widget client");
                        conn.close(1000, "probe");
                        return;
                    }
                    boolean tokenOk = validToken(handshake.getResourceDescriptor());
                    BridgeDiag.log(tokenOk ? "WS_CLIENT_OPEN" : "WS_CLIENT_REJECTED",
                            "remote=" + conn.getRemoteSocketAddress()
                            + " ua=[" + handshake.getFieldValue("User-Agent") + "]"
                            + " origin=[" + handshake.getFieldValue("Origin") + "]"
                            + " rblClient=[" + clientTag(handshake) + "]");
                    if (!tokenOk) { conn.close(1008, "invalid lab token"); return; }
                    conn.setAttachment("client");
                    try {
                        JSONObject mode = new JSONObject();
                        mode.put("type", "widget_mode");
                        mode.put("enabled", widgetClientsEnabled);
                        conn.send(mode.toString());
                    } catch (Exception ignored) { }
                }
                @Override public void onClose(WebSocket conn, int code, String reason, boolean remote) {
                    ScheduledFuture<?> subscription = widgetSubscriptions.remove(conn);
                    if (subscription != null) subscription.cancel(false);
                    if ("client".equals(conn.getAttachment())) {
                        BridgeDiag.log("WS_CLIENT_CLOSE", "code=" + code + " remote=" + remote + " reason=[" + reason + "]");
                    }
                }
                @Override public void onMessage(WebSocket conn, String message) {
                    // Whitelist: only a connection that passed the LAB_TOKEN check in onOpen is
                    // marked "client". Probes, rejected clients and anything unmarked are dropped.
                    if (!"client".equals(conn.getAttachment())) {
                        BridgeDiag.log("WS_MESSAGE_BLOCKED", "attachment=" + conn.getAttachment());
                        conn.close(1008, "not authorised");
                        return;
                    }
                    try {
                        JSONObject request = null;
                        if (message != null && message.trim().startsWith("{")) {
                            try { request = new JSONObject(message); } catch (Exception ignored) {}
                        }
                        if (request != null && "widget_subscribe".equals(request.optString("type"))) {
                            subscribeWidget(conn, request);
                        }
                        else if (request != null && "widget_unsubscribe".equals(request.optString("type"))) {
                            ScheduledFuture<?> subscription = widgetSubscriptions.remove(conn);
                            if (subscription != null) subscription.cancel(false);
                            JSONObject ack = new JSONObject();
                            ack.put("ok", true);
                            ack.put("type", "widget_unsubscribed");
                            conn.send(ack.toString());
                        }
                        else {
                            BridgeDiag.log("WS_MESSAGE_REJECTED", "widget protocol only");
                            conn.close(1008, "widget protocol only");
                        }
                    } catch (Exception e) {
                        try {
                            JSONObject error = new JSONObject();
                            error.put("ok", false);
                            error.put("error", "invalid_request");
                            error.put("detail", e.getMessage() == null ? "Invalid JSON" : e.getMessage());
                            conn.send(error.toString());
                        } catch (Exception ignored) {}
                    }
                }
                @Override public void onError(WebSocket conn, Exception ex) {
                    if (conn == null) {
                        BridgeDiag.log("WS_ERROR", "server " + ex);
                    } else {
                        Object kind = conn.getAttachment();
                        if ("client".equals(kind)) {
                            BridgeDiag.log("WS_CLIENT_ERROR", String.valueOf(ex));
                        } else if (!"probe".equals(kind)) {
                            // Bare TCP probes or pre-handshake failures: logged at most once a minute.
                            long now = System.currentTimeMillis();
                            if (now - lastPreHandshakeErrLog > 60000L) {
                                lastPreHandshakeErrLog = now;
                                BridgeDiag.log("WS_PREHANDSHAKE_ERROR", String.valueOf(ex));
                            }
                        }
                    }
                    if (conn == null) handleServerFailure(this, ex);
                    else Log.w("REVisionWidgetRuntime", "WebSocket client error", ex);
                }
                @Override public void onStart() {
                    synchronized (RevisionWidgetRuntimeService.this) {
                        if (!destroyed && server == this) {
                            listening = true;
                            serverStarting = false;
                            recoveryAttempt = 0;
                        }
                    }
                    BridgeDiag.log("WS_LISTENING", "port=" + WS_PORT);
                    maybeEnableWidgetClients();
                    Log.i("REVisionWidgetRuntime", "Listening on 127.0.0.1:" + WS_PORT);
                }
            };
            server = candidate;
            candidate.setReuseAddr(true);
            candidate.start();
        } catch (Exception e) {
            server = null;
            listening = false;
            serverStarting = false;
            BridgeDiag.log("WS_ERROR", "start failed: " + e);
            Log.e("REVisionWidgetRuntime", "Cannot start local WebSocket", e);
            scheduleServerRestart();
        }
    }


    /**
     * Widget data is pushed over the authenticated RE:Vision Widget Runtime WebSocket.
     * Device and ping topics are served only from RE:Vision Widget Runtime-owned data sources.
     */
    private void subscribeWidget(WebSocket conn, JSONObject request) throws Exception {
        String topic = request.optString("topic", "").trim();
        if (!widgetClientsEnabled || !subsystemStarted) {
            JSONObject mode = new JSONObject();
            mode.put("type", "widget_mode");
            mode.put("enabled", false);
            conn.send(mode.toString());
            return;
        }
        final long intervalMs;
        if ("dashboard".equals(topic)) intervalMs = 5_000L;
        else if ("wifi".equals(topic) || "ping-history".equals(topic)) intervalMs = 5_000L;
        else {
            JSONObject error = new JSONObject();
            error.put("ok", false);
            error.put("type", "widget_error");
            error.put("error", "unknown_widget_topic");
            error.put("topic", topic);
            conn.send(error.toString());
            return;
        }

        ScheduledFuture<?> previous = widgetSubscriptions.remove(conn);
        if (previous != null) previous.cancel(false);

        JSONObject ack = new JSONObject();
        ack.put("ok", true);
        ack.put("type", "widget_subscribed");
        ack.put("topic", topic);
        ack.put("intervalMs", intervalMs);
        conn.send(ack.toString());

        ScheduledFuture<?> task = widgetPushExecutor.scheduleAtFixedRate(() -> {
            if (!widgetClientsEnabled || !subsystemStarted) return;
            if (!conn.isOpen()) {
                ScheduledFuture<?> current = widgetSubscriptions.remove(conn);
                if (current != null) current.cancel(false);
                return;
            }
            try {
                JSONObject payload;
                if ("wifi".equals(topic)) {
                    payload = wifiStatus();
                    payload.put("ok", true);
                    payload.put("service", "REVisionWidgetRuntime");
                } else if ("dashboard".equals(topic)) {
                    payload = widgetDeviceMonitor == null
                            ? widgetErrorJson("device_monitor_unavailable")
                            : widgetDeviceMonitor.dashboardStatus();
                    if (widgetDeviceMonitor != null) payload.put("wifi", wifiStatus());
                } else {
                    payload = widgetDeviceMonitor == null
                            ? widgetErrorJson("device_monitor_unavailable")
                            : widgetDeviceMonitor.pingHistory();
                }
                payload.put("topic", topic);
                JSONObject message = new JSONObject();
                message.put("type", "widget_data");
                message.put("topic", topic);
                message.put("payload", payload);
                if (widgetClientsEnabled && subsystemStarted && conn.isOpen()) {
                    conn.send(message.toString());
                }
                BridgeDiag.log("WS_WIDGET_PUSH", "topic=" + topic + " ok=" + payload.optBoolean("ok"));
            } catch (Exception error) {
                try {
                    JSONObject message = new JSONObject();
                    message.put("type", "widget_error");
                    message.put("topic", topic);
                    message.put("ok", false);
                    message.put("error", error.getClass().getSimpleName());
                    if (conn.isOpen()) conn.send(message.toString());
                } catch (Exception ignored) {}
                BridgeDiag.log("WS_WIDGET_PUSH_ERROR", "topic=" + topic + " type=" + error.getClass().getSimpleName());
            }
        }, 0L, intervalMs, TimeUnit.MILLISECONDS);
        widgetSubscriptions.put(conn, task);
        BridgeDiag.log("WS_WIDGET_SUBSCRIBE", "topic=" + topic + " intervalMs=" + intervalMs);
    }

    /** Legacy loopback HTTP compatibility facade; current widgets use WebSocket on WS_PORT. */
    private synchronized void startHttpServer() {
        if (destroyed || (httpServerThread != null && httpServerThread.isAlive())) return;
        Thread worker = new Thread(() -> {
            ServerSocket listener = null;
            try {
                listener = new ServerSocket();
                listener.setReuseAddress(true);
                listener.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), HTTP_PORT), 16);
                httpServerSocket = listener;
                BridgeDiag.log("WIDGET_HTTP_LISTENING", "127.0.0.1:" + HTTP_PORT);
                recoveryHandler.post(this::maybeEnableWidgetClients);
                while (!destroyed && !listener.isClosed()) {
                    Socket client = listener.accept();
                    client.setSoTimeout(8000);
                    try { httpWorkers.execute(() -> handleWidgetHttp(client)); }
                    catch (RuntimeException rejected) {
                        try { client.close(); } catch (IOException ignored) {}
                        BridgeDiag.log("WIDGET_HTTP_REJECTED", "worker pool unavailable");
                    }
                }
            } catch (IOException error) {
                if (!destroyed) {
                    BridgeDiag.log("WIDGET_HTTP_ERROR", error.getClass().getSimpleName());
                    Log.w("REVisionWidgetRuntime", "Widget HTTP listener stopped", error);
                }
            } finally {
                if (listener != null) {
                    try { listener.close(); } catch (IOException ignored) {}
                    if (httpServerSocket == listener) httpServerSocket = null;
                }
                if (!destroyed) recoveryHandler.postDelayed(this::startHttpServer, 3000L);
            }
        }, "revision-lab-widget-http");
        worker.setDaemon(true);
        httpServerThread = worker;
        worker.start();
    }

    private void handleWidgetHttp(Socket socket) {
        try {
            if (socket.getInetAddress() == null || !socket.getInetAddress().isLoopbackAddress()) {
                writeWidgetHttp(socket, 403, widgetErrorJson("loopback_only"));
                return;
            }
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            String requestLine = reader.readLine();
            if (requestLine == null || requestLine.length() > 2048) {
                writeWidgetHttp(socket, 400, widgetErrorJson("invalid_request"));
                return;
            }
            String[] request = requestLine.split(" ");
            if (request.length < 2) {
                writeWidgetHttp(socket, 400, widgetErrorJson("invalid_request"));
                return;
            }
            String method = request[0].trim();
            String path = request[1].split("\\?", 2)[0];
            String header;
            while ((header = reader.readLine()) != null && !header.isEmpty()) {
                if (header.length() > 8192) throw new IOException("header_too_large");
            }
            if ("OPTIONS".equalsIgnoreCase(method)) {
                writeWidgetHttp(socket, 204, new JSONObject());
                return;
            }
            if (!"GET".equalsIgnoreCase(method)) {
                writeWidgetHttp(socket, 405, widgetErrorJson("method_not_allowed"));
                return;
            }
            JSONObject body;
            int status = 200;
            switch (path) {
                case "/health":
                    body = new JSONObject();
                    // Health must never synchronously cold-start Janus. It reports the
                    // last confirmed lease state while the asynchronous mirror worker retries.
                    boolean providerLeaseReady = mirrorMonitoringReady;
                    boolean mirrorReady = providerLeaseReady
                            && widgetDeviceMonitor != null && widgetDeviceMonitor.isReady();
                    body.put("ok", listening && mirrorReady);
                    body.put("service", "REVisionWidgetRuntime");
                    body.put("transport", "widget-http");
                    body.put("widgetMode", subsystemStarted);
                    body.put("widgetClientsEnabled", widgetClientsEnabled);
                    body.put("webSocketReady", listening);
                    body.put("providerLeaseReady", providerLeaseReady);
                    body.put("mirrorReady", mirrorReady);
                    body.put("mirrorStopped", mirrorMonitoringStopped);
                    body.put("mirrorStopInFlight", mirrorStopInFlight.get());
                    body.put("mirrorStartInFlight", mirrorCallInFlight.get());
                    body.put("httpPort", HTTP_PORT);
                    body.put("webSocketPort", WS_PORT);
                    break;
                case "/wifi/status":
                    body = wifiStatus();
                    body.put("ok", true);
                    body.put("service", "REVisionWidgetRuntime");
                    break;
                case "/dashboard/status":
                    body = widgetDeviceMonitor == null
                            ? widgetErrorJson("device_monitor_unavailable")
                            : widgetDeviceMonitor.dashboardStatus();
                    if (widgetDeviceMonitor != null) body.put("wifi", wifiStatus());
                    if (!body.optBoolean("ok")) status = 503;
                    break;
                case "/ping/history":
                    body = widgetDeviceMonitor == null
                            ? widgetErrorJson("device_monitor_unavailable")
                            : widgetDeviceMonitor.pingHistory();
                    if (!body.optBoolean("ok")) status = 503;
                    break;
                default:
                    body = widgetErrorJson("not_found");
                    status = 404;
                    break;
            }
            BridgeDiag.log("WIDGET_HTTP_REQUEST", "path=" + path + " status=" + status);
            writeWidgetHttp(socket, status, body);
        } catch (Exception error) {
            BridgeDiag.log("WIDGET_HTTP_ERROR", error.getClass().getSimpleName());
            try {
                JSONObject body = widgetErrorJson("widget_gateway_error");
                body.put("detail", error.getClass().getSimpleName());
                writeWidgetHttp(socket, 500, body);
            } catch (Exception ignored) {}
        } finally {
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    private JSONObject widgetErrorJson(String code) {
        JSONObject result = new JSONObject();
        try { result.put("ok", false); result.put("error", code); }
        catch (Exception ignored) {}
        return result;
    }

    private void writeWidgetHttp(Socket socket, int status, JSONObject payload) throws IOException {
        byte[] bytes = payload.toString().getBytes(StandardCharsets.UTF_8);
        String reason = status == 200 ? "OK" : status == 204 ? "No Content"
                : status == 400 ? "Bad Request" : status == 403 ? "Forbidden"
                : status == 404 ? "Not Found" : status == 405 ? "Method Not Allowed"
                : status == 503 ? "Service Unavailable" : "Internal Server Error";
        OutputStream output = socket.getOutputStream();
        String headers = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Connection: close\r\n"
                + "Cache-Control: no-store\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Access-Control-Allow-Methods: GET, OPTIONS\r\n"
                + "Access-Control-Allow-Headers: Content-Type\r\n\r\n";
        output.write(headers.getBytes(StandardCharsets.US_ASCII));
        output.write(bytes);
        output.flush();
    }

    private void requestGatewayPing(String gateway, Network wifiNetwork) {
        if (destroyed || gateway == null || gateway.isEmpty() || wifiNetwork == null) return;
        long now = System.currentTimeMillis();
        if (gateway.equals(gatewayPingAddress)
                && (gatewayPingRunning.get()
                || (gatewayPingMeasuredAtMs > 0L && now - gatewayPingMeasuredAtMs < 10_000L))) return;
        if (!gatewayPingRunning.compareAndSet(false, true)) return;
        gatewayPingAddress = gateway;
        gatewayPingState = "checking";
        gatewayPingMs = null;
        Thread probe = new Thread(() -> {
            CountDownLatch finished = new CountDownLatch(1);
            try {
                InetAddress target = InetAddress.getByName(gateway);
                Ping ping = new Ping(target, new Ping.PingListener() {
                    @Override public void onPing(long timeMs) {
                        publishGatewayPing(gateway, timeMs >= 0 ? "ok" : "timeout",
                                timeMs >= 0 ? timeMs : null);
                        finished.countDown();
                    }
                    @Override public void onPingException(Exception error) {
                        publishGatewayPing(gateway, "error", null);
                        finished.countDown();
                    }
                });
                ping.setTimeoutMs(1000);
                ping.setNetwork(wifiNetwork);
                ping.run();
                if (!finished.await(1300L, TimeUnit.MILLISECONDS)) {
                    publishGatewayPing(gateway, "timeout", null);
                }
            } catch (Exception error) {
                publishGatewayPing(gateway, "error", null);
            } finally {
                gatewayPingRunning.set(false);
                if (gatewayPingThread == Thread.currentThread()) gatewayPingThread = null;
            }
        }, "revision-lab-gateway-ping");
        probe.setDaemon(true);
        gatewayPingThread = probe;
        probe.start();
    }

    private void publishGatewayPing(String gateway, String state, Long latencyMs) {
        if (destroyed || !gateway.equals(gatewayPingAddress)) return;
        gatewayPingState = state;
        gatewayPingMs = latencyMs;
        gatewayPingMeasuredAtMs = System.currentTimeMillis();
    }


    private void handleServerFailure(WebSocketServer failedServer, Exception error) {
        synchronized (this) {
            if (server != failedServer) return;
            server = null;
            listening = false;
            serverStarting = false;
        }
        Log.e("REVisionWidgetRuntime", "Local WebSocket listener failed; scheduling recovery", error);
        scheduleServerRestart();
    }

    private void scheduleServerRestart() {
        final long delay;
        synchronized (this) {
            if (destroyed) return;
            int index = Math.min(recoveryAttempt, RESTART_DELAYS_MS.length - 1);
            delay = RESTART_DELAYS_MS[index];
            recoveryAttempt++;
        }
        recoveryHandler.removeCallbacks(restartServerRunnable);
        recoveryHandler.postDelayed(restartServerRunnable, delay);
        Log.w("REVisionWidgetRuntime", "WebSocket recovery scheduled in " + delay + " ms");
    }

    private JSONObject wifiStatus() throws Exception {
        JSONObject state = new JSONObject();
        WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        boolean enabled = false;
        try { enabled = wifi != null && wifi.isWifiEnabled(); }
        catch (SecurityException e) { Log.w("REVisionWidgetRuntime", "Cannot read Wi-Fi enabled state", e); }
        state.put("enabled", enabled);
        ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        Network active = cm == null ? null : cm.getActiveNetwork();
        NetworkCapabilities caps = active == null || cm == null ? null : cm.getNetworkCapabilities(active);
        boolean connected = caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
        state.put("connected", connected);
        String ssid = "";
        String ipAddress = "";
        String gatewayAddress = "";
        boolean ssidResolvedFromSavedNetworkId = false;
        WifiInfo info = null;
        if (connected && cm != null) {
            try {
                LinkProperties properties = cm.getLinkProperties(active);
                if (properties != null) {
                    for (LinkAddress address : properties.getLinkAddresses()) {
                        InetAddress inet = address.getAddress();
                        if (inet instanceof java.net.Inet4Address && !inet.isLoopbackAddress() && !inet.isLinkLocalAddress()) {
                            ipAddress = inet.getHostAddress();
                            break;
                        }
                    }
                    for (RouteInfo route : properties.getRoutes()) {
                        if (route == null || !route.isDefaultRoute()) continue;
                        InetAddress gateway = route.getGateway();
                        if (gateway instanceof java.net.Inet4Address && !gateway.isLoopbackAddress() && !gateway.isLinkLocalAddress()) {
                            gatewayAddress = gateway.getHostAddress();
                            break;
                        }
                    }
                }
            } catch (SecurityException e) {
                Log.w("REVisionWidgetRuntime", "Cannot read Wi-Fi link properties", e);
            }
        }
        if (wifi != null) {
            try {
                info = wifi.getConnectionInfo();
                if (info != null && info.getSSID() != null) ssid = info.getSSID().replace("\"", "");
                if ((ssid.isEmpty() || "<unknown ssid>".equalsIgnoreCase(ssid))
                        && info != null && info.getNetworkId() >= 0
                        && checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                                == PackageManager.PERMISSION_GRANTED) {
                    java.util.List<WifiConfiguration> saved = wifi.getConfiguredNetworks();
                    if (saved != null) {
                        for (WifiConfiguration config : saved) {
                            if (config != null && config.networkId == info.getNetworkId()
                                    && config.SSID != null) {
                                ssid = config.SSID.replace("\"", "");
                                ssidResolvedFromSavedNetworkId = true;
                                break;
                            }
                        }
                    }
                }
                if (ipAddress.isEmpty() && info != null && info.getIpAddress() != 0) {
                    int ip = info.getIpAddress();
                    ipAddress = (ip & 0xff) + "." + ((ip >> 8) & 0xff) + "." + ((ip >> 16) & 0xff) + "." + ((ip >> 24) & 0xff);
                }
            } catch (SecurityException e) {
                Log.w("REVisionWidgetRuntime", "SSID hidden by Android permission policy", e);
            }
        }
        if ("<unknown ssid>".equalsIgnoreCase(ssid)) ssid = "";
        state.put("ssid", ssid);
        state.put("ssidAvailable", !ssid.isEmpty());
        state.put("ssidResolvedFromSavedNetworkId", ssidResolvedFromSavedNetworkId);
        state.put("ipAddress", ipAddress);
        state.put("gatewayAddress", gatewayAddress);
        if (!gatewayAddress.isEmpty() && active != null) requestGatewayPing(gatewayAddress, active);
        state.put("gatewayPingState", gatewayAddress.isEmpty() ? "unavailable" : gatewayPingState);
        if (gatewayPingMs != null && "ok".equals(gatewayPingState)) state.put("gatewayPingMs", gatewayPingMs);
        else state.put("gatewayPingMs", JSONObject.NULL);
        if (info != null) {
            try {
                state.put("rssi", info.getRssi());
                state.put("signalLevel", WifiManager.calculateSignalLevel(info.getRssi(), 5));
            } catch (RuntimeException ignored) {}
        }
        boolean secured = false;
        boolean securityAvailable = Build.VERSION.SDK_INT >= 31 && info != null;
        if (securityAvailable) {
            try { secured = info.getCurrentSecurityType() != 0; }
            catch (RuntimeException ignored) { securityAvailable = false; }
        }
        state.put("secured", secured);
        state.put("securityAvailable", securityAvailable);
        return state;
    }

    /** Identify local clients without writing the LAB_TOKEN into diagnostics. */
    private String clientTag(ClientHandshake handshake) {
        String header = handshake.getFieldValue("X-RBL-Client");
        if (header != null && !header.trim().isEmpty()) return safeClientTag(header);
        try {
            URI uri = URI.create(handshake.getResourceDescriptor());
            String query = uri.getRawQuery();
            if (query != null) {
                for (String pair : query.split("&")) {
                    String[] parts = pair.split("=", 2);
                    if (parts.length == 2 && "client".equals(parts[0])) {
                        return safeClientTag(URLDecoder.decode(parts[1],
                                StandardCharsets.UTF_8.name()));
                    }
                }
            }
        } catch (Exception ignored) {}
        return "";
    }

    private String safeClientTag(String value) {
        if (value == null) return "";
        String clean = value.trim();
        if (clean.matches("[A-Za-z0-9._-]{1,32}")) return clean;
        return "untrusted";
    }

    private boolean validToken(String resource) {
        try {
            URI uri = URI.create(resource);
            String query = uri.getRawQuery();
            if (query == null) return false;
            for (String pair : query.split("&")) {
                String[] parts = pair.split("=", 2);
                if (parts.length == 2 && "token".equals(parts[0])) {
                    return LAB_TOKEN.equals(URLDecoder.decode(parts[1], StandardCharsets.UTF_8.name()));
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(CHANNEL, "RE:Vision RE:Vision Widget Runtime",
                    NotificationManager.IMPORTANCE_LOW);
            getSystemService(NotificationManager.class).createNotificationChannel(channel);
        }
    }

    @Override public void onTaskRemoved(Intent rootIntent) {
        BridgeDiag.log("TASK_REMOVED", "listening=" + listening);
        super.onTaskRemoved(rootIntent);
    }

    @Override public void onTrimMemory(int level) {
        BridgeDiag.log("TRIM_MEMORY", "level=" + level);
        super.onTrimMemory(level);
    }

    @Override public void onDestroy() {
        BridgeDiag.log("SERVICE_DESTROY", "listening=" + listening + " serverObject=" + (server != null));
        destroyed = true;
        Thread gatewayProbe = gatewayPingThread;
        gatewayPingThread = null;
        if (gatewayProbe != null) gatewayProbe.interrupt();
        gatewayPingRunning.set(false);
        sendWidgetModeChanged(false);
        if (subsystemStarted) notifyWidgetClientsDisabled();
        // Fire-and-forget release: do not make service destruction depend on Janus.
        if (mirrorProviderClient != null && (mirrorLeaseMayExist || mirrorCallInFlight.get())) {
            Bundle off = new Bundle();
            off.putBoolean("enabled", false);
            mirrorProviderClient.sendNoWait("set_widget_monitoring", null, off);
        }
        BridgeDiag.setServiceAlive(false);
        if (screenReceiver != null) {
            try { unregisterReceiver(screenReceiver); } catch (RuntimeException ignored) {}
            screenReceiver = null;
        }
        subsystemStarted = false;
        recoveryHandler.removeCallbacks(restartServerRunnable);
        recoveryHandler.removeCallbacks(enableWidgetClientsRunnable);
        ServerSocket widgetSocket = httpServerSocket;
        httpServerSocket = null;
        if (widgetSocket != null) { try { widgetSocket.close(); } catch (IOException ignored) {} }
        Thread widgetThread = httpServerThread;
        if (widgetThread != null) widgetThread.interrupt();
        httpWorkers.shutdownNow();
        for (ScheduledFuture<?> task : widgetSubscriptions.values()) task.cancel(false);
        widgetSubscriptions.clear();
        widgetPushExecutor.shutdownNow();
        if (widgetDeviceMonitor != null) {
            widgetDeviceMonitor.stop();
            widgetDeviceMonitor = null;
        }
        recoveryHandler.removeCallbacks(watchdogRunnable);
        listening = false;
        serverStarting = false;
        BridgeDiag.stopHeartbeat();
        BridgeDiag.unregisterSystemObservers();
        if (mirrorProviderClient != null) {
            mirrorProviderClient.close();
            mirrorProviderClient = null;
        }
        if (server != null) {
            try { server.stop(1000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            server = null;
        }
        stopForeground(true);
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
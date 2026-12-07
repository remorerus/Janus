package com.remorerus.revisionbridgelab;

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
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

import org.java_websocket.WebSocket;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.server.WebSocketServer;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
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
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;

public final class LocalBridgeService extends Service {
    public static final String ACTION_START = "com.remorerus.revisionbridgelab.START";
    public static final String LAB_TOKEN = "revision-lab-only";
    private static final int WS_PORT = 38765;
    private static final int HTTP_PORT = 38764;
    private static final long DASHBOARD_CACHE_MS = 20_000L;
    private static final long PING_HISTORY_CACHE_MS = 4_500L;
    private static final String CHANNEL = "revision_bridge_lab";
    private static final String[] JANUS_PACKAGES = {"com.ymid.wakeonlan.diagnostic", "com.ymid.wakeonlan"};
    private WebSocketServer server;
    private volatile ServerSocket httpServerSocket;
    private volatile Thread httpServerThread;
    private final ExecutorService httpWorkers = Executors.newFixedThreadPool(3);
    private final ScheduledExecutorService widgetPushExecutor = Executors.newScheduledThreadPool(3);
    private final ConcurrentHashMap<WebSocket, ScheduledFuture<?>> widgetSubscriptions = new ConcurrentHashMap<>();
    private volatile JSONObject dashboardCache;
    private volatile long dashboardCacheAtMs;
    private volatile JSONObject pingHistoryCache;
    private volatile long pingHistoryCacheAtMs;
    private final AtomicBoolean gatewayPingRunning = new AtomicBoolean(false);
    private volatile String gatewayPingAddress = "";
    private volatile String gatewayPingState = "unavailable";
    private volatile Long gatewayPingMs;
    private volatile long gatewayPingMeasuredAtMs;
    private BroadcastReceiver screenReceiver;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Handler recoveryHandler = new Handler(Looper.getMainLooper());
    private static final long[] RESTART_DELAYS_MS = {1000L, 2000L, 5000L, 10000L, 30000L};
    private final Runnable restartServerRunnable = this::startServer;
    private static final long WATCHDOG_INTERVAL_MS = 15000L;
    private final Runnable watchdogRunnable = new Runnable() {
        @Override public void run() {
            if (destroyed) return;
            boolean recover;
            synchronized (LocalBridgeService.this) {
                // A bind attempt that never reaches onStart must not block recovery forever.
                if (serverStarting && System.currentTimeMillis() - serverStartAt > 10000L) {
                    Log.w("RevisionBridgeLab", "WebSocket start timed out; clearing stale start state");
                    serverStarting = false;
                    listening = false;
                }
                recover = !serverStarting && (server == null || !listening);
            }
            if (recover) {
                Log.w("RevisionBridgeLab", "Watchdog detected an incomplete WebSocket start; recovering");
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
    private volatile int recoveryAttempt;
    private volatile long lastPreHandshakeErrLog;

    @Override public void onCreate() {
        super.onCreate();
        startedAt = System.currentTimeMillis();
        BridgeDiag.init(this);
        BridgeDiag.startHeartbeat();
        BridgeDiag.setServiceAlive(true);
        BridgeDiag.log("SERVICE_CREATE", "startedAt=" + startedAt);
        try { screenReceiver = BridgeDiag.registerScreen(this); }
        catch (RuntimeException e) { BridgeDiag.log("SCREEN_RECEIVER_ERROR", String.valueOf(e)); }
        createChannel();
        Notification n = new Notification.Builder(this, CHANNEL)
                .setContentTitle("RE:Vision Bridge Lab")
                .setContentText("Локальный канал управления активен")
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setOngoing(true).build();
        startForeground(WS_PORT, n);
        startServer();
        startHttpServer();
        recoveryHandler.postDelayed(watchdogRunnable, WATCHDOG_INTERVAL_MS);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        BridgeDiag.log("SERVICE_START_COMMAND", "action=" + (intent == null ? "null-intent(restart)" : intent.getAction())
                + " flags=" + flags + " startId=" + startId + " listening=" + listening
                + " serverObject=" + (server != null) + " starting=" + serverStarting);
        // Re-enter the guarded startup path; stale object/start states are handled below.
        startServer();
        startHttpServer();
        return START_STICKY;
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
                Log.w("RevisionBridgeLab", "Unable to close stale WebSocket instance", e);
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
                        BridgeDiag.log("WS_PROBE_OPEN", "journal probe, closing; it can never run commands");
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
                        else if (request != null && "command".equals(request.optString("type"))) {
                            String cmdName = request.optString("command", "");
                            BridgeDiag.log("COMMAND_RECEIVED", "command=" + cmdName);
                            JSONObject result = handleCommand(request);
                            BridgeDiag.log("COMMAND_EXECUTED", "command=" + cmdName + " ok=" + result.optBoolean("ok")
                                    + " verified=" + result.optBoolean("verified")
                                    + " error=" + result.optString("error", "-"));
                            if ("status".equals(cmdName)) {
                                BridgeDiag.logStatusSnapshot(result);
                            }
                            conn.send(result.toString());
                        }
                        else {
                            JSONObject response = new JSONObject();
                            response.put("ok", true);
                            response.put("service", "RevisionBridgeLab");
                            response.put("echo", message);
                            conn.send(response.toString());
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
                    else Log.w("RevisionBridgeLab", "WebSocket client error", ex);
                }
                @Override public void onStart() {
                    synchronized (LocalBridgeService.this) {
                        if (!destroyed && server == this) {
                            listening = true;
                            serverStarting = false;
                            recoveryAttempt = 0;
                        }
                    }
                    BridgeDiag.log("WS_LISTENING", "port=" + WS_PORT);
                    Log.i("RevisionBridgeLab", "Listening on 127.0.0.1:" + WS_PORT);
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
            Log.e("RevisionBridgeLab", "Cannot start local WebSocket", e);
            scheduleServerRestart();
        }
    }


    /**
     * Widget data is pushed over the authenticated Bridge Lab WebSocket.
     * Voice Bridge remains the authoritative source for device and ping data.
     */
    private void subscribeWidget(WebSocket conn, JSONObject request) throws Exception {
        String topic = request.optString("topic", "").trim();
        final long intervalMs;
        if ("dashboard".equals(topic)) intervalMs = 30_000L;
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
                    payload.put("service", "RevisionBridgeLab");
                } else if ("dashboard".equals(topic)) {
                    payload = cachedVoiceSnapshot("/dashboard/status", DASHBOARD_CACHE_MS, true);
                } else {
                    payload = cachedVoiceSnapshot("/ping/history", PING_HISTORY_CACHE_MS, false);
                }
                JSONObject message = new JSONObject();
                message.put("type", "widget_data");
                message.put("topic", topic);
                message.put("payload", payload);
                if (conn.isOpen()) conn.send(message.toString());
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
                    Log.w("RevisionBridgeLab", "Widget HTTP listener stopped", error);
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
                    body.put("ok", true);
                    body.put("service", "RevisionBridgeLab");
                    body.put("transport", "widget-http");
                    body.put("httpPort", HTTP_PORT);
                    body.put("webSocketPort", WS_PORT);
                    break;
                case "/wifi/status":
                    body = wifiStatus();
                    body.put("ok", true);
                    body.put("service", "RevisionBridgeLab");
                    break;
                case "/dashboard/status":
                    body = cachedVoiceSnapshot(path, DASHBOARD_CACHE_MS, true);
                    if (!body.optBoolean("ok")) status = 503;
                    break;
                case "/ping/history":
                    body = cachedVoiceSnapshot(path, PING_HISTORY_CACHE_MS, false);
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

    private synchronized JSONObject cachedVoiceSnapshot(String path, long ttlMs, boolean dashboard) {
        long now = System.currentTimeMillis();
        JSONObject cached = dashboard ? dashboardCache : pingHistoryCache;
        long cachedAt = dashboard ? dashboardCacheAtMs : pingHistoryCacheAtMs;
        if (cached != null && now - cachedAt <= ttlMs) {
            try {
                JSONObject result = new JSONObject(cached.toString());
                result.put("bridgeLabCached", true);
                result.put("bridgeLabStale", false);
                return result;
            } catch (Exception ignored) {}
        }
        HttpURLConnection connection = null;
        try {
            String upstreamPath = dashboard
                    ? "/widget-data/dashboard"
                    : "/widget-data/ping-history";
            // Voice Bridge owns the imported device data; Bridge Lab only serves
            // the widget-facing HTTP facade and keeps its existing short cache.
            connection = (HttpURLConnection) new URL("http://127.0.0.1:38768" + upstreamPath).openConnection();
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(2500);
            // Dashboard refresh may include live LAN discovery plus SSH/Agent verification.
            // Keep this below the widget's 30-second request deadline with a safety margin.
            connection.setReadTimeout(dashboard ? 25000 : 5000);
            connection.setRequestProperty("Accept", "application/json");
            int code = connection.getResponseCode();
            if (code < 200 || code >= 300) throw new IOException("voice_bridge_http_" + code);
            String responseText;
            try (InputStream input = connection.getInputStream()) { responseText = readUtf8(input); }
            JSONObject fresh = new JSONObject(responseText);
            if (!fresh.optBoolean("ok", false)) throw new IOException("voice_bridge_payload_not_ok");
            if (dashboard) {
                dashboardCache = new JSONObject(fresh.toString());
                dashboardCacheAtMs = now;
            } else {
                pingHistoryCache = new JSONObject(fresh.toString());
                pingHistoryCacheAtMs = now;
            }
            fresh.put("bridgeLabCached", false);
            fresh.put("bridgeLabStale", false);
            return fresh;
        } catch (Exception error) {
            BridgeDiag.log("WIDGET_PROXY_ERROR", "path=" + path + " type=" + error.getClass().getSimpleName());
            if (cached != null) {
                try {
                    JSONObject stale = new JSONObject(cached.toString());
                    stale.put("bridgeLabCached", true);
                    stale.put("bridgeLabStale", true);
                    return stale;
                } catch (Exception ignored) {}
            }
            JSONObject failure = widgetErrorJson("voice_bridge_unavailable");
            try { failure.put("detail", error.getClass().getSimpleName()); } catch (Exception ignored) {}
            return failure;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private String readUtf8(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int count;
        while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
        return output.toString("UTF-8");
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
        if (gateway == null || gateway.isEmpty() || wifiNetwork == null) return;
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
            }
        }, "revision-lab-gateway-ping");
        probe.setDaemon(true);
        probe.start();
    }

    private void publishGatewayPing(String gateway, String state, Long latencyMs) {
        if (!gateway.equals(gatewayPingAddress)) return;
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
        Log.e("RevisionBridgeLab", "Local WebSocket listener failed; scheduling recovery", error);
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
        Log.w("RevisionBridgeLab", "WebSocket recovery scheduled in " + delay + " ms");
    }

    private JSONObject handleCommand(JSONObject request) throws Exception {
        String command = request.optString("command", "");
        JSONObject response = new JSONObject();
        response.put("service", "RevisionBridgeLab");
        response.put("command", command);
        switch (command) {
            case "aiui_diag_report": {
                JSONArray events = request.optJSONArray("events");
                if (events == null || events.length() < 1 || events.length() > 40) {
                    response.put("ok", false);
                    response.put("error", "invalid_aiui_diag_batch");
                    response.put("detail", "Ожидается от 1 до 40 диагностических событий.");
                    break;
                }
                String reportId = safeDiagValue(request.optString("reportId", ""), 32);
                int accepted = 0;
                long firstTimeMs = Long.MAX_VALUE;
                long lastTimeMs = 0L;
                for (int i = 0; i < events.length(); i++) {
                    JSONObject item = events.optJSONObject(i);
                    if (item == null) continue;
                    String eventName = item.optString("event", "");
                    if (!isAllowedAiuiDiagEvent(eventName)) continue;
                    String clientCommand = safeDiagCommand(item.optString("command", ""));
                    int attempt = Math.max(0, Math.min(3, item.optInt("attempt", 0)));
                    long eventTimeMs = Math.max(0L, item.optLong("timeMs", 0L));
                    String detail = safeDiagValue(item.optString("detail", ""), 100);
                    BridgeDiag.log("AIUI_DIAG_EVENT", "clientTimeMs=" + eventTimeMs
                            + " command=" + clientCommand + " attempt=" + attempt
                            + " event=" + eventName + " detail=[" + detail + "]");
                    if (eventTimeMs > 0) {
                        firstTimeMs = Math.min(firstTimeMs, eventTimeMs);
                        lastTimeMs = Math.max(lastTimeMs, eventTimeMs);
                    }
                    accepted++;
                }
                response.put("ok", accepted == events.length());
                response.put("received", accepted);
                response.put("reportId", reportId);
                if (accepted != events.length()) {
                    response.put("error", "invalid_aiui_diag_event");
                    response.put("detail", "Некоторые события не прошли проверку.");
                } else {
                    BridgeDiag.log("AIUI_DIAG_BATCH_COMPLETE", "reportId=" + reportId
                            + " count=" + accepted + " firstClientTimeMs=" + firstTimeMs
                            + " lastClientTimeMs=" + lastTimeMs);
                }
                break;
            }
            case "status":
                response.put("ok", true);
                response.put("running", listening);
                response.put("serverState", listening ? "LISTENING"
                        : (serverStarting ? "STARTING"
                        : (server != null ? "SERVER_OBJECT_NOT_LISTENING"
                        : (recoveryAttempt > 0 ? "RECOVERING" : "STOPPED"))));
                response.put("serverObjectPresent", server != null);
                response.put("recoveryAttempt", recoveryAttempt);
                response.put("uptimeMs", Math.max(0, System.currentTimeMillis() - startedAt));
                response.put("widgetHttpPort", HTTP_PORT);
                response.put("accessibilityEnabled", WifiAccessibilityService.isEnabled(this));
                response.put("accessibilityConnected", WifiAccessibilityService.isConnected());
                response.put("accessibilityDiagnostic", WifiAccessibilityService.getLastUiDiagnostic());
                response.put("wifi", wifiStatus());
                response.put("diagnostics", BridgeDiag.environmentSnapshot(this));
                break;
            case "open_accessibility_settings":
                openSystemScreen(Settings.ACTION_ACCESSIBILITY_SETTINGS, response, "accessibility_settings");
                response.put("accessibilityEnabled", WifiAccessibilityService.isEnabled(this));
                break;
            case "open_wifi_settings":
                openSystemScreen(Settings.ACTION_WIFI_SETTINGS, response, "wifi_settings");
                break;
            case "connect_wifi": {
                String network = request.optString("network", "").trim();
                String ssid;
                if ("Studio".equalsIgnoreCase(network) || "Студио".equalsIgnoreCase(network)) ssid = "Studio";
                else if ("Local_Network_5G".equalsIgnoreCase(network)
                        || "Локал Нетворк".equalsIgnoreCase(network)) ssid = "Local_Network_5G";
                else {
                    response.put("ok", false);
                    response.put("error", "unknown_network");
                    response.put("detail", "Разрешены только Studio и Local_Network_5G.");
                    break;
                }
                if (!WifiAccessibilityService.isEnabled(this)
                        || !WifiAccessibilityService.isConnected()) {
                    response.put("ok", false);
                    response.put("error", "accessibility_not_ready");
                    response.put("detail", "Служба RE:Vision — управление Wi-Fi не подключена. Открой специальные возможности, выключи и снова включи эту службу, затем повтори команду.");
                    response.put("targetSsid", ssid);
                    break;
                }
                JSONObject current = wifiStatus();
                if (current.optBoolean("connected") && ssid.equalsIgnoreCase(current.optString("ssid"))) {
                    response.put("ok", true);
                    response.put("alreadyConnected", true);
                    response.put("verified", true);
                    response.put("targetSsid", ssid);
                    response.put("wifi", current);
                    response.put("message", "Уже подключено к " + ssid + ".");
                    break;
                }
                WifiAccessibilityService.queueNetwork(this, ssid);
                boolean opened = launchActivity(new Intent(Settings.ACTION_WIFI_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                response.put("ok", opened);
                response.put("opened", opened);
                response.put("targetSsid", ssid);
                response.put("selectionPending", opened);
                response.put("selectionRequired", false);
                response.put("verified", false);
                response.put("wifi", wifiStatus());
                response.put("message", opened
                        ? "Список Wi-Fi открыт. Мост попробует выбрать сохранённую сеть " + ssid
                            + ". Если Android запросит пароль или подтверждение, потребуется ручное действие."
                        : "Не удалось открыть системные настройки Wi-Fi.");
                if (!opened) response.put("error", "wifi_settings_unavailable");
                break;
            }
            case "wifi_enable":
            case "wifi_disable": {
                long toggleStartedAt = SystemClock.elapsedRealtime();
                boolean enabled = "wifi_enable".equals(command);
                JSONObject before = wifiStatus();
                BridgeDiag.log("WIFI_TOGGLE_BEGIN", "requestedEnabled=" + enabled
                        + " beforeEnabled=" + before.optBoolean("enabled")
                        + " beforeConnected=" + before.optBoolean("connected")
                        + " a11yEnabled=" + WifiAccessibilityService.isEnabled(this)
                        + " a11yConnected=" + WifiAccessibilityService.isConnected()
                        + " locationFineGranted="
                        + (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                                == android.content.pm.PackageManager.PERMISSION_GRANTED));
                // RV101 research found a Rokid-specific persisted setting consumed by
                // AssistServer. Request only the documented/proven ON value here.
                // OFF is intentionally not sent: symmetry has not been verified on-device.
                if (enabled) requestRokidWifiEnableSetting(response);
                if (before.optBoolean("enabled") == enabled) {
                    response.put("ok", true);
                    response.put("verified", true);
                    response.put("alreadyInRequestedState", true);
                    response.put("wifi", before);
                    response.put("message", enabled ? "Wi-Fi уже включён." : "Wi-Fi уже выключен.");
                    BridgeDiag.log("WIFI_TOGGLE_RESULT", "requestedEnabled=" + enabled
                            + " method=already_in_requested_state verified=true"
                            + " elapsedMs=" + (SystemClock.elapsedRealtime() - toggleStartedAt)
                            + " afterEnabled=" + before.optBoolean("enabled")
                            + " afterConnected=" + before.optBoolean("connected"));
                    break;
                }
                // First try the same legacy API path used by the original Voice Bridge.
                // This lab APK deliberately targets API 28; Android 10+ still allows
                // setWifiEnabled() for legacy-target apps (subject to OEM policy).
                boolean legacyAccepted = false;
                try {
                    WifiManager wifiManager = (WifiManager) getApplicationContext()
                            .getSystemService(WIFI_SERVICE);
                    legacyAccepted = wifiManager != null && wifiManager.setWifiEnabled(enabled);
                    response.put("legacyApiAccepted", legacyAccepted);
                } catch (RuntimeException e) {
                    response.put("legacyApiError", e.getClass().getSimpleName()
                            + (e.getMessage() == null ? "" : ": " + e.getMessage()));
                    Log.w("RevisionBridgeLab", "Legacy WifiManager toggle rejected; trying Accessibility fallback", e);
                }
                if (legacyAccepted && waitForWifiState(enabled, 12000L)) {
                    JSONObject actual = wifiStatus();
                    response.put("ok", true);
                    response.put("verified", true);
                    response.put("method", "WifiManager.setWifiEnabled(targetSdk=28)");
                    response.put("requestedEnabled", enabled);
                    response.put("wifi", actual);
                    response.put("message", enabled
                            ? "Wi-Fi включён через совместимый системный API и проверен."
                            : "Wi-Fi выключен через совместимый системный API и проверен.");
                    BridgeDiag.log("WIFI_TOGGLE_RESULT", "requestedEnabled=" + enabled
                            + " method=WifiManager.setWifiEnabled"
                            + " legacyAccepted=true verified=true"
                            + " elapsedMs=" + (SystemClock.elapsedRealtime() - toggleStartedAt)
                            + " beforeEnabled=" + before.optBoolean("enabled")
                            + " afterEnabled=" + actual.optBoolean("enabled")
                            + " afterConnected=" + actual.optBoolean("connected"));
                    break;
                }

                // If OEM policy rejects the legacy API or it does not reach the
                // requested state, fall back to the system UI + Accessibility.
                if (!WifiAccessibilityService.isEnabled(this)
                        || !WifiAccessibilityService.isConnected()) {
                    response.put("ok", false);
                    response.put("error", legacyAccepted ? "legacy_api_not_verified" : "accessibility_not_ready");
                    response.put("detail", legacyAccepted
                            ? "Системный API принял запрос, но Wi-Fi не перешёл в нужное состояние; Accessibility fallback не подключён."
                            : "Системный API не разрешил переключение, а служба RE:Vision — управление Wi-Fi не подключена.");
                    JSONObject actual = wifiStatus();
                    response.put("wifi", actual);
                    BridgeDiag.log("WIFI_TOGGLE_RESULT", "requestedEnabled=" + enabled
                            + " method=legacy_api_no_a11y_fallback"
                            + " legacyAccepted=" + legacyAccepted + " verified=false"
                            + " error=" + response.optString("error", "-")
                            + " elapsedMs=" + (SystemClock.elapsedRealtime() - toggleStartedAt)
                            + " beforeEnabled=" + before.optBoolean("enabled")
                            + " afterEnabled=" + actual.optBoolean("enabled")
                            + " a11yEnabled=" + WifiAccessibilityService.isEnabled(this)
                            + " a11yConnected=" + WifiAccessibilityService.isConnected());
                    break;
                }
                WifiAccessibilityService.queueWifiToggle(this, enabled);
                Intent panel = new Intent("android.settings.panel.action.INTERNET_CONNECTIVITY")
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                boolean opened = launchActivity(panel);
                if (!opened) opened = launchActivity(new Intent(Settings.ACTION_WIFI_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                boolean verified = opened && waitForWifiState(enabled, 12000L);
                if (!verified) WifiAccessibilityService.clearPending(this);
                JSONObject actual = wifiStatus();
                response.put("ok", verified);
                response.put("opened", opened);
                response.put("requestedEnabled", enabled);
                response.put("verified", verified);
                response.put("wifi", actual);
                response.put("accessibilityEnabled", WifiAccessibilityService.isEnabled(this));
                response.put("accessibilityConnected", WifiAccessibilityService.isConnected());
                response.put("accessibilityDiagnostic", WifiAccessibilityService.getLastUiDiagnostic());
                response.put("message", verified
                        ? (enabled ? "Wi-Fi включён и проверен." : "Wi-Fi выключен и проверен.")
                        : (opened
                            ? "Android открыл панель, но фактическое состояние Wi-Fi не изменилось. Команда не выполнена."
                            : "Не удалось открыть системную панель Wi-Fi."));
                BridgeDiag.log("WIFI_TOGGLE_RESULT", "requestedEnabled=" + enabled
                        + " method=accessibility_ui"
                        + " legacyAccepted=" + legacyAccepted + " panelOpened=" + opened
                        + " verified=" + verified
                        + " elapsedMs=" + (SystemClock.elapsedRealtime() - toggleStartedAt)
                        + " beforeEnabled=" + before.optBoolean("enabled")
                        + " afterEnabled=" + actual.optBoolean("enabled")
                        + " afterConnected=" + actual.optBoolean("connected")
                        + " a11yEnabled=" + WifiAccessibilityService.isEnabled(this)
                        + " a11yConnected=" + WifiAccessibilityService.isConnected()
                        + " a11yInterrupted=" + WifiAccessibilityService.isInterrupted());
                if (!verified) {
                    response.put("error", opened ? "wifi_toggle_not_verified" : "wifi_panel_unavailable");
                    response.put("detail", opened
                            ? "Не удалось подтвердить переключение Wi-Fi за 12 секунд. Фактическое состояние enabled=" + actual.optBoolean("enabled") + ". Accessibility enabled=" + WifiAccessibilityService.isEnabled(this) + ", connected=" + WifiAccessibilityService.isConnected() + ". Диагностика: " + WifiAccessibilityService.getLastUiDiagnostic()
                            : "Android не смог открыть панель управления Wi-Fi.");
                }
                break;
            }
            case "open_janus": {
                Intent launch = null;
                String targetPackage = "";
                for (String candidate : JANUS_PACKAGES) {
                    launch = getPackageManager().getLaunchIntentForPackage(candidate);
                    if (launch != null) {
                        targetPackage = candidate;
                        break;
                    }
                }
                if (launch == null) {
                    response.put("ok", false);
                    response.put("error", "janus_not_found");
                    response.put("checkedPackages", new JSONArray(JANUS_PACKAGES));
                    response.put("detail", "Не найдено установленное приложение RE:Vision.");
                    break;
                }
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                boolean launched = launchActivity(launch);
                response.put("ok", launched);
                response.put("accepted", launched);
                if (!launched) response.put("error", "janus_launch_blocked");
                response.put("package", targetPackage);
                response.put("message", "Запрос на открытие RE:Vision передан Android.");
                break;
            }
            default:
                response.put("ok", false);
                response.put("error", "unknown_command");
                response.put("detail", "Неизвестная команда: " + command);
        }
        return response;
    }

    static Intent createRokidWifiEnableIntent() {
        Intent intent = new Intent("com.rokid.os.master.assist.server.cmd");
        intent.setPackage("com.rokid.os.sprite.assistserver");
        intent.putExtra("cmd_type", "setting_change");
        intent.putExtra("value",
                "[{\"key\":\"settings_wifi_enable\",\"value\":\"true\"}]");
        return intent;
    }

    /**
     * Ask RV101 AssistServer to persist its Wi-Fi-enabled preference.
     *
     * sendBroadcast() has no delivery/result acknowledgement; the caller must
     * still verify WifiManager state and must not treat this request as success.
     */
    private void requestRokidWifiEnableSetting(JSONObject response) {
        try {
            sendBroadcast(createRokidWifiEnableIntent());
            BridgeDiag.log("WIFI_ASSISTSERVER_BROADCAST",
                    "setting=settings_wifi_enable=true receiverConfirmed=false");
            response.put("rokidAssistServerBroadcastRequested", true);
            response.put("rokidAssistServerSetting", "settings_wifi_enable=true");
            response.put("rokidAssistServerReceiverConfirmed", false);
        } catch (Exception e) {
            BridgeDiag.log("WIFI_ASSISTSERVER_BROADCAST_ERROR",
                    e.getClass().getSimpleName());
            Log.w("RevisionBridgeLab", "Rokid AssistServer Wi-Fi preference request failed", e);
            try {
                response.put("rokidAssistServerBroadcastRequested", false);
                response.put("rokidAssistServerError", e.getClass().getSimpleName());
            } catch (Exception ignored) {}
        }
    }

    private boolean waitForWifiState(boolean desired, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            try {
                WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
                if (wifi != null && wifi.isWifiEnabled() == desired) return true;
            } catch (SecurityException e) {
                Log.w("RevisionBridgeLab", "Cannot verify Wi-Fi state", e);
            }
            try { Thread.sleep(200L); }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    private JSONObject wifiStatus() throws Exception {
        JSONObject state = new JSONObject();
        WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        boolean enabled = false;
        try { enabled = wifi != null && wifi.isWifiEnabled(); }
        catch (SecurityException e) { Log.w("RevisionBridgeLab", "Cannot read Wi-Fi enabled state", e); }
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
                Log.w("RevisionBridgeLab", "Cannot read Wi-Fi link properties", e);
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
                Log.w("RevisionBridgeLab", "SSID hidden by Android permission policy", e);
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

    private void openSystemScreen(String action, JSONObject response, String mode) throws Exception {
        boolean opened = launchActivity(new Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        response.put("ok", opened);
        response.put("accepted", opened);
        response.put("opened", opened);
        response.put("mode", mode);
        if (!opened) response.put("error", "system_screen_launch_blocked");
    }

    private boolean launchActivity(Intent intent) {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Boolean> launched = new AtomicReference<>(false);
        mainHandler.post(() -> {
            try { startActivity(intent); launched.set(true); }
            catch (Exception e) { Log.e("RevisionBridgeLab", "Unable to launch activity: " + intent.getAction(), e); }
            finally { latch.countDown(); }
        });
        try { return latch.await(3, TimeUnit.SECONDS) && Boolean.TRUE.equals(launched.get()); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
    }

    private boolean isAllowedAiuiDiagEvent(String eventName) {
        switch (eventName) {
            case "CONNECT_START":
            case "WEBSOCKET_OPEN":
            case "WEBSOCKET_ERROR":
            case "WEBSOCKET_CLOSE":
            case "COMMAND_SEND_ERROR":
            case "COMMAND_RESPONSE":
            case "RESPONSE_PARSE_ERROR":
            case "TIMEOUT":
            case "RETRY_SCHEDULED":
            case "WEBSOCKET_CREATE_ERROR":
            case "DIAG_REPORT_SEND_ERROR":
            case "DIAG_REPORT_NOT_ACCEPTED":
                return true;
            default:
                return false;
        }
    }

    private String safeDiagCommand(String value) {
        if (value == null) return "unknown";
        String clean = value.trim();
        return clean.matches("[A-Za-z0-9_]{1,32}") ? clean : "unknown";
    }

    private String safeDiagValue(String value, int maxLength) {
        if (value == null) return "";
        String clean = value.replace('\n', ' ').replace('\r', ' ').trim();
        clean = clean.replaceAll("[^A-Za-z0-9_.=:-]", "_");
        return clean.length() > maxLength ? clean.substring(0, maxLength) : clean;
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
            NotificationChannel channel = new NotificationChannel(CHANNEL, "RE:Vision Bridge Lab",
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
        BridgeDiag.setServiceAlive(false);
        if (screenReceiver != null) {
            try { unregisterReceiver(screenReceiver); } catch (RuntimeException ignored) {}
            screenReceiver = null;
        }
        destroyed = true;
        recoveryHandler.removeCallbacks(restartServerRunnable);
        ServerSocket widgetSocket = httpServerSocket;
        httpServerSocket = null;
        if (widgetSocket != null) { try { widgetSocket.close(); } catch (IOException ignored) {} }
        Thread widgetThread = httpServerThread;
        if (widgetThread != null) widgetThread.interrupt();
        httpWorkers.shutdownNow();
        for (ScheduledFuture<?> task : widgetSubscriptions.values()) task.cancel(false);
        widgetSubscriptions.clear();
        widgetPushExecutor.shutdownNow();
        recoveryHandler.removeCallbacks(watchdogRunnable);
        listening = false;
        serverStarting = false;
        if (server != null) {
            try { server.stop(1000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            server = null;
        }
        stopForeground(true);
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
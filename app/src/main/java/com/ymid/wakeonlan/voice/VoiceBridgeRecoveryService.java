package com.ymid.wakeonlan.voice;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.ComponentName;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import com.ymid.wakeonlan.R;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Minimal recovery endpoint on 127.0.0.1:38762.
 *
 * Unlike the full VoiceBridgeAccessibilityService listener, this service does
 * not depend on Android Accessibility being enabled. It exists only after the
 * user has enabled RE:Vision at least once and provides a safe way for the AIUI
 * agent to reopen Android's Accessibility settings after a firmware reset.
 */
public final class VoiceBridgeRecoveryService extends Service {
    private static final String TAG = "VoiceBridgeRecovery";
    private static final String CHANNEL_ID = "revision_voice_bridge";
    private static final int NOTIFICATION_ID = 38762;
    private static final int PORT = 38762;

    private volatile boolean running;
    private volatile ServerSocket serverSocket;
    private volatile Thread serverThread;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Runnable supervisor = new Runnable() {
        @Override
        public void run() {
            // Keep the independent recovery endpoint alive.
            if (!running || serverThread == null || !serverThread.isAlive()) {
                Log.w(TAG, "Recovery watchdog: restarting inactive port " + PORT);
                startServer();
            }

            // Recover port 38761 when Android still has the user's
            // AccessibilityService bound but its HTTP listener has stopped.
            boolean accessibilityEnabled = isAccessibilityEnabled(VoiceBridgeRecoveryService.this);
            // This service runs in :voice_bridge_recovery, so static fields from
            // VoiceBridgeAccessibilityService belong to another process and are
            // never a valid source of connection state. Probe the actual loopback
            // listener instead, then ask the main process to repair it via an
            // explicit, package-internal broadcast.
            boolean mainBridgeRunning = isMainBridgeHealthy();

            if (accessibilityEnabled && !mainBridgeRunning) {
                Intent recover = new Intent(VoiceBridgeRecoveryService.this,
                        VoiceBridgeRecoveryRequestReceiver.class);
                recover.setAction(VoiceBridgeRecoveryRequestReceiver.ACTION_RECOVER);
                sendBroadcast(recover);
                Log.w(TAG, "Main Voice Bridge listener is unreachable; recovery request broadcast sent");
            } else if (!accessibilityEnabled) {
                // Android exclusively controls AccessibilityService enablement.
                // Never try to toggle the user's setting silently.
                Log.w(TAG, "Accessibility is disabled; user action is required to restore port 38761");
            }

            mainHandler.postDelayed(this, 20_000L);
        }
    };

    public static void start(Context context) {
        Intent intent = new Intent(context, VoiceBridgeRecoveryService.class);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent);
            } else {
                context.startService(intent);
            }
        } catch (RuntimeException e) {
            Log.e(TAG, "Unable to start recovery endpoint", e);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        try {
            createNotificationChannel();
            // This is a recovery-only endpoint. A failure to promote it to a
            // foreground service must never crash the user's main RE:Vision UI.
            startForeground(NOTIFICATION_ID, buildNotification());
            startServer();
            mainHandler.postDelayed(supervisor, 20_000L);
        } catch (RuntimeException e) {
            Log.e(TAG, "Recovery endpoint could not start; Accessibility bridge remains independent", e);
            running = false;
            stopSelf();
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startServer();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        mainHandler.removeCallbacks(supervisor);
        ServerSocket socket = serverSocket;
        if (socket != null) {
            try { socket.close(); } catch (Exception ignored) { }
        }
        Thread thread = serverThread;
        if (thread != null) thread.interrupt();
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private synchronized void startServer() {
        if (serverThread != null && serverThread.isAlive()) return;
        running = true;
        serverThread = new Thread(this::serve, "revision-voice-recovery");
        serverThread.start();
    }

    private void serve() {
        long retryDelayMs = 1_000L;
        while (running) {
            try (ServerSocket listener = new ServerSocket()) {
                listener.setReuseAddress(true);
                listener.bind(new java.net.InetSocketAddress(
                        InetAddress.getByName("127.0.0.1"), PORT), 4);
                serverSocket = listener;
                retryDelayMs = 1_000L;
                Log.i(TAG, "Recovery endpoint listening on 127.0.0.1:" + PORT);

                while (running) {
                    try (Socket client = listener.accept()) {
                        client.setSoTimeout(5000);
                        handle(client);
                    } catch (java.net.SocketException e) {
                        if (running) Log.w(TAG, "Recovery listener interrupted; will retry", e);
                        break;
                    } catch (Exception e) {
                        if (running) Log.w(TAG, "Recovery request failed", e);
                    }
                }
            } catch (Exception e) {
                if (running) Log.e(TAG, "Could not bind recovery port " + PORT + "; retrying", e);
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
        Log.i(TAG, "Recovery endpoint server loop stopped");
    }

    private void handle(Socket socket) throws Exception {
        if (socket.getInetAddress() == null || !socket.getInetAddress().isLoopbackAddress()) {
            writeResponse(socket.getOutputStream(), 403, "{\"ok\":false,\"error\":\"loopback_only\"}");
            return;
        }

        BufferedReader reader = new BufferedReader(
                new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
        String requestLine = reader.readLine();
        if (requestLine == null) return;
        String[] request = requestLine.trim().split(" ");
        if (request.length < 2) {
            writeResponse(socket.getOutputStream(), 400, "{\"ok\":false,\"error\":\"invalid_request\"}");
            return;
        }

        String token = null;
        String line;
        while ((line = reader.readLine()) != null && !line.isEmpty()) {
            int separator = line.indexOf(':');
            if (separator > 0 && "x-revision-token".equalsIgnoreCase(line.substring(0, separator).trim())) {
                token = line.substring(separator + 1).trim();
            }
        }

        String method = request[0];
        String path = request[1].split("\\?", 2)[0];
        if ("GET".equals(method) && "/health".equals(path)) {
            boolean enabled = isAccessibilityEnabled(this);
            boolean mainRunning = isMainBridgeHealthy();
            String body = "{\"ok\":true,\"service\":\"RE:Vision recovery\",\"port\":" + PORT
                    + ",\"accessibilityEnabled\":" + enabled
                    + ",\"mainServerRunning\":" + mainRunning
                    + ",\"recoveryServerRunning\":true}";
            writeResponse(socket.getOutputStream(), 200, body);
            return;
        }

        if ("POST".equals(method) && "/accessibility/settings".equals(path)) {
            // This endpoint only opens Android's user-controlled settings screen.
            // It cannot enable Accessibility or execute device commands, so pairing
            // PIN is not required for recovery navigation.
            boolean opened = openAccessibilitySettings();
            if (opened) {
                writeResponse(socket.getOutputStream(), 200,
                        "{\"ok\":true,\"opened\":true,\"accessibilityEnabled\":"
                                + isAccessibilityEnabled(this) + "}");
            } else {
                writeResponse(socket.getOutputStream(), 500,
                        "{\"ok\":false,\"error\":\"accessibility_settings_unavailable\"}");
            }
            return;
        }

        writeResponse(socket.getOutputStream(), 404, "{\"ok\":false,\"error\":\"not_found\"}");
    }

    /**
     * Verify the main bridge with a real HTTP health request. A bare TCP connect
     * followed by close is not a health check: the main server treats it as an
     * incomplete HTTP request and may log a broken pipe while replying with 400.
     */
    private static boolean isMainBridgeHealthy() {
        HttpURLConnection connection = null;
        try {
            URL url = new URL("http://127.0.0.1:38761/health");
            connection = (HttpURLConnection) url.openConnection();
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(1_000);
            connection.setReadTimeout(1_500);
            connection.setUseCaches(false);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("Connection", "close");

            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) return false;

            StringBuilder response = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8))) {
                char[] buffer = new char[512];
                int count;
                while ((count = reader.read(buffer)) != -1 && response.length() < 4096) {
                    response.append(buffer, 0, count);
                }
            }

            String body = response.toString();
            org.json.JSONObject health = new org.json.JSONObject(body);
            return health.optBoolean("ok", false)
                    && "RE:Vision".equals(health.optString("service"))
                    && health.optInt("port", -1) == 38761
                    && health.optBoolean("mainServerRunning", false);
        } catch (Exception unavailable) {
            return false;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static boolean isAccessibilityEnabled(Context context) {
        try {
            String enabled = Settings.Secure.getString(
                    context.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (enabled == null || enabled.isEmpty()) return false;
            String expected = new ComponentName(
                    context.getApplicationContext(), VoiceBridgeAccessibilityService.class).flattenToString();
            for (String item : enabled.split(":")) {
                if (expected.equalsIgnoreCase(item.trim())) return true;
            }
        } catch (RuntimeException e) {
            Log.e(TAG, "Unable to read Android Accessibility state", e);
        }
        return false;
    }

    private boolean isAuthorized(String supplied) {
        if (supplied == null) return false;
        byte[] expected = VoiceBridgeAccessibilityService.getOrCreateAccessToken(this)
                .getBytes(StandardCharsets.UTF_8);
        byte[] actual = supplied.getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(expected, actual);
    }

    private boolean openAccessibilitySettings() {
        final boolean[] opened = new boolean[1];
        final CountDownLatch latch = new CountDownLatch(1);
        mainHandler.post(() -> {
            try {
                Intent intent = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(intent);
                opened[0] = true;
            } catch (Exception e) {
                Log.e(TAG, "Unable to open Accessibility settings", e);
            } finally {
                latch.countDown();
            }
        });
        try {
            return latch.await(4, TimeUnit.SECONDS) && opened[0];
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                getString(R.string.voice_bridge_notification_title),
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription(getString(R.string.voice_bridge_notification_text));
        channel.setShowBadge(false);
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) manager.createNotificationChannel(channel);
    }

    private Notification buildNotification() {
        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher_off)
                .setContentTitle(getString(R.string.voice_bridge_notification_title))
                .setContentText("Канал восстановления Voice Bridge активен")
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build();
    }

    private static void writeResponse(OutputStream output, int status, String body) throws Exception {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String reason = status == 200 ? "OK" : status == 401 ? "Unauthorized"
                : status == 403 ? "Forbidden" : status == 404 ? "Not Found" : "Internal Server Error";
        String headers = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Connection: close\r\n\r\n";
        output.write(headers.getBytes(StandardCharsets.US_ASCII));
        output.write(bytes);
        output.flush();
    }
}

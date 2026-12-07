package com.remorerus.revisionbridgelab;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.handshake.ServerHandshake;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.net.URI;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.net.Socket;
import java.net.ServerSocket;
import java.io.OutputStream;
import java.io.InputStreamReader;
import java.io.BufferedReader;
import org.java_websocket.WebSocket;
import org.java_websocket.server.WebSocketServer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public final class LocalBridgeServiceTest {
    @Test public void websocketRejectsCommandMessagesAndAcceptsOnlyWidgetProtocol() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Intent launch = new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        Activity activity = InstrumentationRegistry.getInstrumentation().startActivitySync(launch);
        Intent service = new Intent(context, LocalBridgeService.class).setAction(LocalBridgeService.ACTION_START);
        context.startForegroundService(service);
        InstrumentationRegistry.getInstrumentation().runOnMainSync(activity::finish);

        CountDownLatch closeLatch = new CountDownLatch(1);
        AtomicReference<Integer> closeCode = new AtomicReference<>();
        AtomicReference<String> error = new AtomicReference<>();
        WebSocketClient client = new WebSocketClient(new URI(
                "ws://127.0.0.1:38765/bridge?token=" + LocalBridgeService.LAB_TOKEN)) {
            @Override public void onOpen(ServerHandshake handshake) {
                send("{\"type\":\"command\",\"command\":\"status\"}");
            }
            @Override public void onMessage(String message) {
                error.set("Unexpected server response: " + message);
            }
            @Override public void onClose(int code, String reason, boolean remote) {
                closeCode.set(code);
                closeLatch.countDown();
            }
            @Override public void onError(Exception ex) { error.set(ex.toString()); }
        };
        try {
            assertTrue("WebSocket did not connect: " + error.get(),
                    client.connectBlocking(8, TimeUnit.SECONDS));
            assertTrue("non-widget message was not rejected", closeLatch.await(5, TimeUnit.SECONDS));
            assertEquals(Integer.valueOf(1008), closeCode.get());
            assertNull("server must not answer command messages", error.get());
        } finally {
            client.close();
            context.stopService(service);
        }
    }
    @Test public void serviceRestartsWebSocketAfterPortConflictIsReleased() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Intent service = new Intent(context, LocalBridgeService.class)
                .setAction(LocalBridgeService.ACTION_START);
        context.stopService(service);
        Thread.sleep(500L);

        CountDownLatch blockerStarted = new CountDownLatch(1);
        WebSocketServer blocker = new WebSocketServer(new InetSocketAddress(
                InetAddress.getByName("127.0.0.1"), 38765)) {
            @Override public void onOpen(WebSocket conn, ClientHandshake handshake) {}
            @Override public void onClose(WebSocket conn, int code, String reason, boolean remote) {}
            @Override public void onMessage(WebSocket conn, String message) {}
            @Override public void onError(WebSocket conn, Exception ex) {}
            @Override public void onStart() { blockerStarted.countDown(); }
        };
        blocker.setReuseAddr(true);

        try {
            blocker.start();
            assertTrue("Port-conflict fixture did not start",
                    blockerStarted.await(5, TimeUnit.SECONDS));

            context.startForegroundService(service);
            // Allow the lab server's first bind attempt and first backoff retry to occur.
            Thread.sleep(1500L);
        } finally {
            try { blocker.stop(1000); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw e;
            }
        }

        boolean recovered = false;
        long deadline = System.currentTimeMillis() + 15000L;
        while (System.currentTimeMillis() < deadline && !recovered) {
            recovered = canReadLiveStatus();
            if (!recovered) Thread.sleep(300L);
        }

        context.stopService(service);
        assertTrue("Bridge Lab did not recover its WebSocket listener after the port became free",
                recovered);
    }

    @Test public void widgetHttpGatewayServesLocalHealthAndWifiSnapshot() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Intent launch = new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        Activity activity = InstrumentationRegistry.getInstrumentation().startActivitySync(launch);
        Intent service = new Intent(context, LocalBridgeService.class).setAction(LocalBridgeService.ACTION_START);
        context.startForegroundService(service);
        try {
            org.json.JSONObject health = new org.json.JSONObject(readWidgetEndpoint("/health"));
            assertTrue(health.toString(), health.optBoolean("ok"));
            assertEquals(38764, health.optInt("httpPort"));
            assertEquals(38765, health.optInt("webSocketPort"));
            org.json.JSONObject wifi = new org.json.JSONObject(readWidgetEndpoint("/wifi/status"));
            assertTrue(wifi.toString(), wifi.optBoolean("ok"));
            assertTrue(wifi.toString(), wifi.has("enabled"));
            assertTrue(wifi.toString(), wifi.has("connected"));
            assertTrue(wifi.toString(), wifi.has("ipAddress"));
            assertTrue(wifi.toString(), wifi.has("gatewayAddress"));
            assertTrue(wifi.toString(), wifi.has("gatewayPingState"));
        } finally {
            context.stopService(service);
            InstrumentationRegistry.getInstrumentation().runOnMainSync(activity::finish);
        }
    }

    @Test public void dashboardAndPingEndpointsNeverProxyToExternalServices() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Intent service = new Intent(context, LocalBridgeService.class)
                .setAction(LocalBridgeService.ACTION_START);
        context.startForegroundService(service);
        try {
            for (String path : new String[]{"/dashboard/status", "/ping/history"}) {
                HttpURLConnection connection = (HttpURLConnection)
                        new URL("http://127.0.0.1:38764" + path).openConnection();
                connection.setConnectTimeout(1500);
                connection.setReadTimeout(2000);
                try {
                    assertEquals("endpoint must not proxy upstream data: " + path,
                            503, connection.getResponseCode());
                    String body;
                    try (java.io.InputStream input = connection.getErrorStream();
                         java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream()) {
                        byte[] buffer = new byte[1024];
                        int count;
                        while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
                        body = new String(output.toByteArray(), StandardCharsets.UTF_8);
                    }
                    org.json.JSONObject json = new org.json.JSONObject(body);
                    assertFalse(json.toString(), json.optBoolean("ok"));
                    assertEquals("local_data_not_configured", json.optString("error"));
                    assertEquals("BridgeLab", json.optString("source"));
                } finally {
                    connection.disconnect();
                }
            }
        } finally {
            context.stopService(service);
        }
    }

    private static String readWidgetEndpoint(String path) throws Exception {
        long deadline = System.currentTimeMillis() + 10000L;
        Exception lastError = null;
        while (System.currentTimeMillis() < deadline) {
            HttpURLConnection connection = null;
            try {
                connection = (HttpURLConnection) new URL("http://127.0.0.1:38764" + path).openConnection();
                connection.setConnectTimeout(700);
                connection.setReadTimeout(1500);
                int code = connection.getResponseCode();
                assertEquals("unexpected status for " + path, 200, code);
                try (java.io.InputStream input = connection.getInputStream();
                     java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream()) {
                    byte[] buffer = new byte[1024];
                    int count;
                    while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
                    return new String(output.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
                }
            } catch (Exception error) {
                lastError = error;
                Thread.sleep(200L);
            } finally {
                if (connection != null) connection.disconnect();
            }
        }
        throw new AssertionError("widget HTTP endpoint did not start: " + path, lastError);
    }

    private static boolean canReadLiveStatus() throws Exception {
        CountDownLatch responseLatch = new CountDownLatch(1);
        AtomicReference<String> response = new AtomicReference<>();
        WebSocketClient client = new WebSocketClient(new URI(
                "ws://127.0.0.1:38765/bridge?token=" + LocalBridgeService.LAB_TOKEN)) {
            @Override public void onOpen(ServerHandshake handshake) {
                send("{\"type\":\"widget_subscribe\",\"topic\":\"wifi\"}");
            }
            @Override public void onMessage(String message) {
                response.set(message);
                responseLatch.countDown();
                close();
            }
            @Override public void onClose(int code, String reason, boolean remote) {}
            @Override public void onError(Exception ex) {}
        };
        try {
            if (!client.connectBlocking(1, TimeUnit.SECONDS)) return false;
            if (!responseLatch.await(1, TimeUnit.SECONDS)) return false;
            org.json.JSONObject json = new org.json.JSONObject(response.get());
            return json.optBoolean("ok") && "widget_subscribed".equals(json.optString("type"));
        } catch (Exception ignored) {
            return false;
        } finally {
            client.close();
        }
    }

    @Test public void legacyTargetSdkCanToggleWifiRadioAndRestoreOriginalState() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        assertEquals("Bridge Lab must use the proven legacy target SDK",
                28, context.getApplicationInfo().targetSdkVersion);
        android.net.wifi.WifiManager wifi = (android.net.wifi.WifiManager)
                context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        assertNotNull("WifiManager unavailable in emulator", wifi);
        boolean original = wifi.isWifiEnabled();
        try {
            @SuppressWarnings("deprecation")
            boolean enableAccepted = wifi.setWifiEnabled(true);
            assertTrue("Legacy WifiManager rejected Wi-Fi enable", enableAccepted);
            assertTrue("Wi-Fi radio did not enable",
                    awaitWifiState(wifi, true, 12000L));

            @SuppressWarnings("deprecation")
            boolean disableAccepted = wifi.setWifiEnabled(false);
            assertTrue("Legacy WifiManager rejected Wi-Fi disable", disableAccepted);
            assertTrue("Wi-Fi radio did not disable",
                    awaitWifiState(wifi, false, 12000L));
        } finally {
            if (wifi.isWifiEnabled() != original) {
                @SuppressWarnings("deprecation")
                boolean restoreAccepted = wifi.setWifiEnabled(original);
                assertTrue("Could not restore emulator Wi-Fi state", restoreAccepted);
                assertTrue("Emulator Wi-Fi state was not restored",
                        awaitWifiState(wifi, original, 12000L));
            }
        }
    }

    private static boolean awaitWifiState(android.net.wifi.WifiManager wifi,
                                          boolean desired, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (wifi.isWifiEnabled() == desired) return true;
            Thread.sleep(200L);
        }
        return wifi.isWifiEnabled() == desired;
    }

}

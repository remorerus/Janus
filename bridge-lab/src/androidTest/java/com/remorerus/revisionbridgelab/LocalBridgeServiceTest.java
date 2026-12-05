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
    @Test public void foregroundServiceAcceptsLoopbackWebSocketAndEchoesMessage() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Intent launch = new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        Activity activity = InstrumentationRegistry.getInstrumentation().startActivitySync(launch);
        Intent service = new Intent(context, LocalBridgeService.class).setAction(LocalBridgeService.ACTION_START);
        context.startForegroundService(service);
        InstrumentationRegistry.getInstrumentation().runOnMainSync(activity::finish);

        CountDownLatch responseLatch = new CountDownLatch(1);
        AtomicReference<String> response = new AtomicReference<>();
        AtomicReference<String> error = new AtomicReference<>();
        WebSocketClient client = null;
        boolean connected = false;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline && !connected) {
            client = new WebSocketClient(new URI(
                    "ws://127.0.0.1:38765/bridge?token=" + LocalBridgeService.LAB_TOKEN + "&client=instrumentation-test")) {
                @Override public void onOpen(ServerHandshake handshake) { send("instrumentation-ping"); }
                @Override public void onMessage(String message) {
                    response.set(message);
                    responseLatch.countDown();
                    close();
                }
                @Override public void onClose(int code, String reason, boolean remote) {}
                @Override public void onError(Exception ex) { error.set(ex.toString()); }
            };
            try { connected = client.connectBlocking(2, TimeUnit.SECONDS); }
            catch (Exception ex) { error.set(ex.toString()); }
            if (!connected) {
                try { client.closeBlocking(); } catch (Exception ignored) {}
                Thread.sleep(250);
            }
        }
        try {
            assertTrue("loopback WebSocket did not connect: " + error.get(), connected);
            assertTrue("server did not answer; error=" + error.get(),
                    responseLatch.await(5, TimeUnit.SECONDS));
            assertNotNull(response.get());
            assertTrue(response.get(), response.get().contains("\"ok\":true"));
            assertTrue(response.get(), response.get().contains("instrumentation-ping"));
        } finally {
            if (client != null) client.close();
            context.stopService(service);
        }
    }
    @Test public void jsonStatusCommandReportsLiveServiceAndWifiState() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Intent launch = new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        Activity activity = InstrumentationRegistry.getInstrumentation().startActivitySync(launch);
        Intent service = new Intent(context, LocalBridgeService.class).setAction(LocalBridgeService.ACTION_START);
        context.startForegroundService(service);
        CountDownLatch responseLatch = new CountDownLatch(1);
        AtomicReference<String> response = new AtomicReference<>();
        AtomicReference<String> error = new AtomicReference<>();
        WebSocketClient client = new WebSocketClient(new URI(
                "ws://127.0.0.1:38765/bridge?token=" + LocalBridgeService.LAB_TOKEN)) {
            @Override public void onOpen(ServerHandshake handshake) {
                send("{\"type\":\"command\",\"command\":\"status\"}");
            }
            @Override public void onMessage(String message) {
                response.set(message);
                responseLatch.countDown();
                close();
            }
            @Override public void onClose(int code, String reason, boolean remote) {}
            @Override public void onError(Exception ex) { error.set(ex.toString()); }
        };
        try {
            assertTrue("WebSocket did not connect: " + error.get(),
                    client.connectBlocking(8, TimeUnit.SECONDS));
            assertTrue("status response timed out: " + error.get(),
                    responseLatch.await(5, TimeUnit.SECONDS));
            org.json.JSONObject json = new org.json.JSONObject(response.get());
            assertTrue(response.get(), json.optBoolean("ok"));
            assertTrue(response.get(), json.optBoolean("running"));
            assertTrue(response.get(), json.has("wifi"));
            assertTrue(response.get(), json.getJSONObject("wifi").has("enabled"));

            // Safe diagnostics report permission/service state only, never location coordinates
            // or a Wi-Fi network name.
            assertTrue(response.get(), json.has("diagnostics"));
            org.json.JSONObject diagnostics = json.getJSONObject("diagnostics");
            assertTrue(response.get(), diagnostics.has("accessibilityEnabled"));
            assertTrue(response.get(), diagnostics.has("accessibilityConnected"));
            assertTrue(response.get(), diagnostics.has("accessibilityInterrupted"));
            assertTrue(response.get(), diagnostics.has("locationFinePermissionGranted"));
            assertTrue(response.get(), diagnostics.has("locationCoarsePermissionGranted"));
            assertTrue(response.get(), diagnostics.has("locationSystemEnabled"));
            assertTrue(response.get(), diagnostics.has("wifiEnabled"));
            assertTrue(response.get(), diagnostics.has("wifiConnected"));
            assertTrue(response.get(), diagnostics.has("wifiStatePermissionGranted"));
            assertTrue(response.get(), diagnostics.has("wifiChangePermissionGranted"));
            assertTrue(response.get(), diagnostics.has("powerSaveMode"));
            assertTrue(response.get(), diagnostics.has("deviceIdleMode"));
            assertTrue(response.get(), diagnostics.has("interactive"));
            assertTrue(response.get(), diagnostics.has("processImportance"));
            assertTrue(response.get(), diagnostics.has("apiLevel"));
            assertTrue(response.get(), diagnostics.has("processExitHistorySupported"));
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                assertTrue(response.get(), diagnostics.has("lowMemoryKillReportSupported"));
            }
            assertFalse(response.get(), diagnostics.optBoolean("coordinatesRecorded", true));
            assertFalse(response.get(), diagnostics.optBoolean("locationHistoryRecorded", true));
            assertFalse(response.get(), diagnostics.optBoolean("wifiSsidRecorded", true));
        } finally {
            client.close();
            context.stopService(service);
            InstrumentationRegistry.getInstrumentation().runOnMainSync(activity::finish);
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

    @Test public void widgetDashboardAndPingHistoryProxyFromStandaloneVoiceBridge() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        ServerSocket upstream = new ServerSocket();
        upstream.setReuseAddress(true);
        upstream.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 38768), 4);

        Thread fixture = new Thread(() -> {
            for (int requestIndex = 0; requestIndex < 2; requestIndex++) {
                try (Socket client = upstream.accept()) {
                    client.setSoTimeout(3000);
                    BufferedReader reader = new BufferedReader(
                            new InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII));
                    String requestLine = reader.readLine();
                    String header;
                    while ((header = reader.readLine()) != null && !header.isEmpty()) { }
                    String target = requestLine == null ? "" : requestLine.split(" ")[1];
                    int queryIndex = target.indexOf('?');
                    String path = queryIndex >= 0 ? target.substring(0, queryIndex) : target;

                    org.json.JSONObject payload = new org.json.JSONObject();
                    payload.put("ok", true);
                    if ("/widget-data/dashboard".equals(path)) {
                        payload.put("wifi", new org.json.JSONObject()
                                .put("enabled", true).put("connected", true).put("ssid", "STUDIO"));
                        org.json.JSONObject device = new org.json.JSONObject()
                                .put("id", 1).put("name", "STUDIO").put("online", true)
                                .put("ip", "192.168.1.106").put("ipCurrent", true)
                                .put("ssh", 1).put("agent", 1);
                        payload.put("devices", new org.json.JSONArray().put(device));
                    } else if ("/widget-data/ping-history".equals(path)) {
                        org.json.JSONObject device = new org.json.JSONObject()
                                .put("id", 1).put("name", "STUDIO").put("state", "online")
                                .put("samplesMs", new org.json.JSONArray().put(12).put(18));
                        payload.put("devices", new org.json.JSONArray().put(device));
                    } else {
                        payload.put("ok", false);
                        payload.put("error", "unexpected_upstream_path");
                    }

                    byte[] body = payload.toString().getBytes(StandardCharsets.UTF_8);
                    String headers = "HTTP/1.1 200 OK\r\n"
                            + "Content-Type: application/json; charset=utf-8\r\n"
                            + "Content-Length: " + body.length + "\r\n"
                            + "Connection: close\r\n\r\n";
                    OutputStream output = client.getOutputStream();
                    output.write(headers.getBytes(StandardCharsets.US_ASCII));
                    output.write(body);
                    output.flush();
                } catch (Exception error) {
                    return;
                }
            }
        }, "voice-bridge-widget-fixture");
        fixture.start();

        Intent service = new Intent(context, LocalBridgeService.class)
                .setAction(LocalBridgeService.ACTION_START);
        context.startForegroundService(service);
        try {
            org.json.JSONObject dashboard = new org.json.JSONObject(
                    readWidgetEndpoint("/dashboard/status"));
            assertTrue(dashboard.toString(), dashboard.optBoolean("ok"));
            assertEquals("STUDIO", dashboard.getJSONArray("devices")
                    .getJSONObject(0).getString("name"));
            assertEquals("192.168.1.106", dashboard.getJSONArray("devices")
                    .getJSONObject(0).getString("ip"));

            org.json.JSONObject history = new org.json.JSONObject(
                    readWidgetEndpoint("/ping/history"));
            assertTrue(history.toString(), history.optBoolean("ok"));
            assertEquals(2, history.getJSONArray("devices")
                    .getJSONObject(0).getJSONArray("samplesMs").length());
        } finally {
            context.stopService(service);
            upstream.close();
            fixture.join(1500L);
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
                send("{\"type\":\"command\",\"command\":\"status\"}");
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
            return json.optBoolean("ok") && json.optBoolean("running");
        } catch (Exception ignored) {
            return false;
        } finally {
            client.close();
        }
    }

    @Test public void rokidWifiEnableIntentUsesDocumentedAssistServerContract() {
        Intent intent = LocalBridgeService.createRokidWifiEnableIntent();
        assertEquals("com.rokid.os.master.assist.server.cmd", intent.getAction());
        assertEquals("com.rokid.os.sprite.assistserver", intent.getPackage());
        assertEquals("setting_change", intent.getStringExtra("cmd_type"));
        assertEquals("[{\"key\":\"settings_wifi_enable\",\"value\":\"true\"}]",
                intent.getStringExtra("value"));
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

package com.remorerus.revisionbridgelab;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ServerHandshake;
import org.junit.Test;
import org.junit.FixMethodOrder;
import org.junit.runners.MethodSorters;
import org.junit.runner.RunWith;
import java.net.URI;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.net.Socket;
import java.net.ServerSocket;
import java.io.IOException;
import java.io.OutputStream;
import java.io.InputStreamReader;
import java.io.BufferedReader;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
public final class LocalBridgeServiceTest {
    @Test public void test00DashboardPresenceExpiresWhenMeasurementsBecomeStale() {
        long now = System.currentTimeMillis();
        assertTrue("fresh measurement must remain current",
                WidgetDeviceMonitor.isStatusFresh(now - 59000L, now));
        assertFalse("old positive Agent/ping result must expire",
                WidgetDeviceMonitor.isStatusFresh(now - 61000L, now));
        assertFalse("future timestamps must not be treated as fresh",
                WidgetDeviceMonitor.isStatusFresh(now + 1000L, now));
        assertFalse("missing measurement must not be fresh",
                WidgetDeviceMonitor.isStatusFresh(0L, now));
    }

    @Test public void test03WebsocketRejectsCommandMessagesAndAcceptsOnlyWidgetProtocol() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Intent launch = new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        Activity activity = InstrumentationRegistry.getInstrumentation().startActivitySync(launch);
        Intent service = new Intent(context, LocalBridgeService.class).setAction(LocalBridgeService.ACTION_START);
        context.startForegroundService(service);
        assertTrue("Bridge Lab HTTP listener did not start", waitForHttpHealth());

        CountDownLatch closeLatch = new CountDownLatch(1);
        AtomicReference<Integer> closeCode = new AtomicReference<>();
        AtomicReference<String> error = new AtomicReference<>();
        WebSocketClient client = new WebSocketClient(new URI(
                "ws://127.0.0.1:38765/?token=" + LocalBridgeService.LAB_TOKEN)) {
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
            stopBridgeServiceAndWait(context, service);
            InstrumentationRegistry.getInstrumentation().runOnMainSync(activity::finish);
        }
    }
    @Test public void test01ServiceRestartsWebSocketAfterPortConflictIsReleased() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Intent service = new Intent(context, LocalBridgeService.class)
                .setAction(LocalBridgeService.ACTION_START);
        // Opening MainActivity must leave the unified widget mode OFF.
        // The service is started explicitly only after the deliberate port conflict
        // is installed; Activity launch must not restart it in the background.
        Activity activity = launchForegroundHost(context);
        assertTrue("Bridge Lab must remain stopped when its Activity is merely opened",
                waitForListenersStopped(1500L));

        ServerSocket blocker = null;
        boolean recovered = false;
        try {
            blocker = new ServerSocket();
            // Permit rebinding over a recently closed loopback connection in
            // TIME_WAIT; an active listener still prevents this bind.
            blocker.setReuseAddress(true);
            blocker.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 38765));

            context.startForegroundService(service);
            // Let the service encounter the occupied port and schedule recovery.
            Thread.sleep(1500L);
        } finally {
            if (blocker != null) {
                try { blocker.close(); } catch (IOException ignored) {}
            }
        }

        long deadline = System.currentTimeMillis() + 15000L;
        while (System.currentTimeMillis() < deadline && !recovered) {
            recovered = canReadLiveStatus();
            if (!recovered) Thread.sleep(300L);
        }

        stopBridgeServiceAndWait(context, service);
        InstrumentationRegistry.getInstrumentation().runOnMainSync(activity::finish);
        assertTrue("Bridge Lab did not recover its WebSocket listener after the port became free",
                recovered);
    }

    @Test public void test05FullWidgetSubsystemStartStabilityStopAndRestartCycle() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Activity activity = launchForegroundHost(context);
        Intent service = new Intent(context, LocalBridgeService.class)
                .setAction(LocalBridgeService.ACTION_START);
        try {
            assertTrue("Activity launch must not implicitly enable widget mode",
                    waitForListenersStopped(3000L));

            for (int cycle = 1; cycle <= 2; cycle++) {
                context.startForegroundService(service);
                assertTrue("cycle " + cycle + ": HTTP gateway did not start", waitForHttpHealth());

                org.json.JSONObject initial = new org.json.JSONObject(readWidgetEndpoint("/health"));
                assertTrue("cycle " + cycle + ": WebSocket listener not ready: " + initial,
                        initial.optBoolean("webSocketReady"));
                assertEquals(38764, initial.optInt("httpPort"));
                assertEquals(38765, initial.optInt("webSocketPort"));

                org.json.JSONObject wifi = new org.json.JSONObject(readWidgetEndpoint("/wifi/status"));
                assertTrue("cycle " + cycle + ": Wi-Fi status endpoint failed: " + wifi,
                        wifi.optBoolean("ok"));
                assertTrue(wifi.has("enabled"));
                assertTrue(wifi.has("connected"));

                // Keep the complete local transport alive across a sustained observation
                // window. Provider readiness is asserted separately by the cold-start test;
                // this test verifies that the widget gateway itself remains stable.
                long stableUntil = System.currentTimeMillis() + 12000L;
                while (System.currentTimeMillis() < stableUntil) {
                    org.json.JSONObject health = new org.json.JSONObject(readWidgetEndpoint("/health"));
                    assertTrue("cycle " + cycle + ": HTTP/WebSocket lost readiness: " + health,
                            health.optBoolean("webSocketReady"));
                    Thread.sleep(1000L);
                }

                stopBridgeServiceAndWait(context, service);
                assertFalse("cycle " + cycle + ": HTTP listener remained after stop",
                        isAcceptingConnections(38764));
                assertFalse("cycle " + cycle + ": WebSocket listener remained after stop",
                        isAcceptingConnections(38765));
            }
        } finally {
            context.stopService(service);
            InstrumentationRegistry.getInstrumentation().runOnMainSync(activity::finish);
        }
    }

    private static void stopBridgeServiceAndWait(Context context, Intent service) throws Exception {
        context.stopService(service);
        assertTrue("Bridge Lab listeners still accepted connections after service stop",
                waitForListenersStopped(10000L));
    }

    /**
     * Verify that the service no longer accepts connections. Do not assert that
     * the TCP port can immediately be rebound: a recently closed WebSocket may
     * leave the local endpoint in TIME_WAIT even though no listener is running.
     */
    private static boolean waitForListenersStopped(long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (!isAcceptingConnections(38765) && !isAcceptingConnections(38764)) return true;
            Thread.sleep(200L);
        }
        return false;
    }

    private static boolean isAcceptingConnections(int port) {
        try (Socket probe = new Socket()) {
            probe.connect(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 250);
            return true;
        } catch (IOException notListening) {
            return false;
        }
    }

    @Test public void test04WidgetHttpGatewayServesLocalHealthAndWifiSnapshot() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Intent launch = new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        Activity activity = InstrumentationRegistry.getInstrumentation().startActivitySync(launch);
        Intent service = new Intent(context, LocalBridgeService.class).setAction(LocalBridgeService.ACTION_START);
        context.startForegroundService(service);
        try {
            assertTrue("Bridge Lab HTTP listener did not start", waitForHttpHealth());
            org.json.JSONObject health = new org.json.JSONObject(readWidgetEndpoint("/health"));
            assertTrue(health.toString(), health.optBoolean("webSocketReady"));
            assertEquals(38764, health.optInt("httpPort"));
            assertEquals(38765, health.optInt("webSocketPort"));
            if (health.optBoolean("mirrorReady")) {
                assertTrue(health.toString(), health.optBoolean("ok"));
                assertTrue(health.toString(), health.optBoolean("widgetClientsEnabled"));
            } else {
                assertFalse("widget clients must stay disabled without a confirmed Janus snapshot",
                        health.optBoolean("widgetClientsEnabled"));
            }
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

    @Test public void test02DashboardAndPingEndpointsUseOnlyLocalData() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Activity activity = launchForegroundHost(context);
        Intent service = new Intent(context, LocalBridgeService.class)
                .setAction(LocalBridgeService.ACTION_START);
        context.startForegroundService(service);
        try {
            assertTrue("Bridge Lab HTTP listener did not start", waitForHttpHealth());
            // The HTTP gateway must remain usable even when Janus is cold or unavailable.
            // Both endpoints return an explicit 503 with an empty/unknown snapshot in that case.
            for (String path : new String[]{"/dashboard/status", "/ping/history"}) {
                HttpURLConnection connection = (HttpURLConnection)
                        new URL("http://127.0.0.1:38764" + path).openConnection();
                connection.setConnectTimeout(1500);
                connection.setReadTimeout(2000);
                try {
                    int statusCode = connection.getResponseCode();
                    assertTrue("unexpected local response for " + path + ": " + statusCode,
                            statusCode == 200 || statusCode == 503);
                    String body;
                    java.io.InputStream responseStream = statusCode >= 400
                            ? connection.getErrorStream() : connection.getInputStream();
                    try (java.io.InputStream input = responseStream;
                         java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream()) {
                        byte[] buffer = new byte[1024];
                        int count;
                        while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
                        body = new String(output.toByteArray(), StandardCharsets.UTF_8);
                    }
                    org.json.JSONObject json = new org.json.JSONObject(body);
                    String expectedSource = path.equals("/dashboard/status") ? "Janus" : "BridgeLab";
                    assertEquals(expectedSource, json.optString("source"));
                    if (statusCode == 503) {
                        assertFalse(json.toString(), json.optBoolean("ok"));
                        assertEquals("janus_unavailable_no_cached_snapshot", json.optString("error"));
                    } else {
                        assertTrue(json.toString(), json.optBoolean("ok"));
                        assertNotNull("local snapshot must include devices", json.optJSONArray("devices"));
                    }
                } finally {
                    connection.disconnect();
                }
            }
        } finally {
            context.stopService(service);
            InstrumentationRegistry.getInstrumentation().runOnMainSync(activity::finish);
        }
    }


    @Test public void test00AColdProviderStartReceivesDashboardAndPingHistoryWithoutOpeningJanus() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        try {
            context.getPackageManager().getPackageInfo("com.ymid.wakeonlan", 0);
        } catch (Exception missingHostApp) {
            org.junit.Assume.assumeNoException("Janus provider host app is not installed", missingHostApp);
        }
        Intent service = new Intent(context, LocalBridgeService.class)
                .setAction(LocalBridgeService.ACTION_START);
        context.startForegroundService(service);
        try {
            assertTrue("Bridge Lab HTTP listener did not start independently of Janus",
                    waitForHttpHealth());
            boolean mirrorReady = waitForMirrorReady();
            assertTrue("Bridge Lab HTTP listener died while Janus Provider was cold-starting",
                    waitForHttpHealth());
            org.json.JSONObject health = new org.json.JSONObject(readWidgetEndpoint("/health"));
            assertTrue("WebSocket listener must remain alive independently of Janus: " + health,
                    health.optBoolean("webSocketReady"));
            if (!mirrorReady) {
                assertFalse("widgets must not activate without a confirmed Janus snapshot: " + health,
                        health.optBoolean("widgetClientsEnabled"));
                HttpURLConnection fallback = (HttpURLConnection)
                        new URL("http://127.0.0.1:38764/dashboard/status").openConnection();
                fallback.setConnectTimeout(1000);
                fallback.setReadTimeout(2000);
                try {
                    assertEquals(503, fallback.getResponseCode());
                    org.json.JSONObject unavailable;
                    try (java.io.InputStream input = fallback.getErrorStream();
                         java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream()) {
                        byte[] buffer = new byte[512];
                        int count;
                        while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
                        unavailable = new org.json.JSONObject(
                                new String(output.toByteArray(), StandardCharsets.UTF_8));
                    }
                    assertFalse(unavailable.toString(), unavailable.optBoolean("ok"));
                    assertEquals("janus_unavailable_no_cached_snapshot",
                            unavailable.optString("error"));
                    assertEquals(0, unavailable.optJSONArray("devices").length());
                } finally {
                    fallback.disconnect();
                }
                return;
            }
            org.json.JSONObject dashboard = readWidgetSocketPayload("dashboard");
            assertTrue("dashboard payload: " + dashboard, dashboard.optBoolean("ok"));
            assertEquals("Janus", dashboard.optString("source"));
            assertNotNull(dashboard.optJSONArray("devices"));
            org.json.JSONArray devices = dashboard.optJSONArray("devices");
            for (int i = 0; i < devices.length(); i++) {
                org.json.JSONObject device = devices.optJSONObject(i);
                if (device == null) continue;
                if (!device.optBoolean("statusFresh", false)) {
                    assertFalse("stale device status must never be reported ONLINE: " + device,
                            device.optBoolean("online", false));
                }
                assertTrue("dashboard must expose Device-page IP: " + device,
                        device.has("revisionDeviceIp"));
                assertTrue("dashboard must expose Device-page IP freshness: " + device,
                        device.has("revisionDeviceIpCurrent"));
                assertEquals("legacy IP alias must mirror Device-page IP",
                        device.optString("revisionDeviceIp", ""), device.optString("ip", ""));
                assertEquals("legacy freshness alias must mirror Device-page freshness",
                        device.optBoolean("revisionDeviceIpCurrent", false),
                        device.optBoolean("ipCurrent", false));
                if (device.optBoolean("revisionDeviceIpCurrent", false)) {
                    assertFalse("current Device-page IP must not be empty: " + device,
                            device.optString("revisionDeviceIp", "").trim().isEmpty());
                }
            }
            org.json.JSONObject wifi = readWidgetSocketPayload("wifi");
            assertTrue("wifi payload: " + wifi, wifi.optBoolean("ok"));
            assertEquals("RevisionBridgeLab", wifi.optString("service"));

            org.json.JSONObject history = readWidgetSocketPayload("ping-history");
            assertTrue("ping-history payload: " + history, history.optBoolean("ok"));
            assertEquals("BridgeLab", history.optString("source"));
            assertNotNull(history.optJSONArray("devices"));
        } finally {
            context.stopService(service);
        }
    }

    private static org.json.JSONObject readWidgetSocketPayload(String topic) throws Exception {
        CountDownLatch payloadLatch = new CountDownLatch(1);
        AtomicReference<org.json.JSONObject> payload = new AtomicReference<>();
        AtomicReference<String> failure = new AtomicReference<>();
        WebSocketClient client = new WebSocketClient(new URI(
                "ws://127.0.0.1:38765/?token=" + LocalBridgeService.LAB_TOKEN)) {
            @Override public void onOpen(ServerHandshake handshake) {
                send("{\"type\":\"widget_subscribe\",\"topic\":\"" + topic + "\"}");
            }
            @Override public void onMessage(String message) {
                try {
                    org.json.JSONObject envelope = new org.json.JSONObject(message);
                    if ("widget_data".equals(envelope.optString("type"))
                            && topic.equals(envelope.optString("topic"))) {
                        org.json.JSONObject candidate = envelope.optJSONObject("payload");
                        if (candidate != null && candidate.optBoolean("ok", false)) {
                            failure.set(null);
                            payload.set(candidate);
                            payloadLatch.countDown();
                            close();
                        } else {
                            // The HTTP/WS listener can be ready before the asynchronous
                            // Janus Provider read completes. Keep the subscription open
                            // for its next update instead of treating the initial
                            // "unavailable" snapshot as the final test result.
                            failure.set("Janus snapshot not ready yet: " + candidate);
                        }
                    } else if ("widget_error".equals(envelope.optString("type"))) {
                        failure.set(envelope.optString("error"));
                        payloadLatch.countDown();
                    }
                } catch (Exception invalid) {
                    failure.set(invalid.toString());
                    payloadLatch.countDown();
                }
            }
            @Override public void onClose(int code, String reason, boolean remote) {
                if (payloadLatch.getCount() > 0) {
                    failure.set("WebSocket closed before " + topic + " payload: code=" + code
                            + " reason=" + reason);
                    payloadLatch.countDown();
                }
            }
            @Override public void onError(Exception error) {
                failure.set(error.toString());
                payloadLatch.countDown();
            }
        };
        try {
            assertTrue("WebSocket did not connect for topic " + topic,
                    client.connectBlocking(8, TimeUnit.SECONDS));
            assertTrue("No widget payload for " + topic + "; error=" + failure.get(),
                    payloadLatch.await(75, TimeUnit.SECONDS));
            if (failure.get() != null) throw new AssertionError("Widget topic " + topic + ": " + failure.get());
            assertNotNull("Missing widget payload for " + topic, payload.get());
            return payload.get();
        } finally {
            client.close();
        }
    }

    private static Activity launchForegroundHost(Context context) {
        Intent launch = new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return InstrumentationRegistry.getInstrumentation().startActivitySync(launch);
    }

    private static boolean waitForMirrorReady() throws Exception {
        long deadline = System.currentTimeMillis() + 30000L;
        while (System.currentTimeMillis() < deadline) {
            HttpURLConnection connection = null;
            try {
                connection = (HttpURLConnection) new URL("http://127.0.0.1:38764/health").openConnection();
                connection.setConnectTimeout(500);
                connection.setReadTimeout(1000);
                if (connection.getResponseCode() == 200) {
                    try (java.io.InputStream input = connection.getInputStream();
                         java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream()) {
                        byte[] buffer = new byte[512];
                        int count;
                        while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
                        org.json.JSONObject health = new org.json.JSONObject(
                                new String(output.toByteArray(), StandardCharsets.UTF_8));
                        if (health.optBoolean("webSocketReady")
                                && health.optBoolean("providerLeaseReady")
                                && health.optBoolean("mirrorReady")
                                && health.optBoolean("widgetClientsEnabled")) return true;
                    }
                }
            } catch (Exception ignored) {
                // Keep waiting while the cold-start Provider is being created/retried.
            } finally {
                if (connection != null) connection.disconnect();
            }
            Thread.sleep(250L);
        }
        return false;
    }

    private static boolean waitForHttpHealth() throws Exception {
        long deadline = System.currentTimeMillis() + 10000L;
        while (System.currentTimeMillis() < deadline) {
            HttpURLConnection connection = null;
            try {
                connection = (HttpURLConnection) new URL("http://127.0.0.1:38764/health").openConnection();
                connection.setConnectTimeout(500);
                connection.setReadTimeout(1000);
                if (connection.getResponseCode() == 200) return true;
            } catch (Exception ignored) {
                Thread.sleep(200L);
            } finally {
                if (connection != null) connection.disconnect();
            }
        }
        return false;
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
                "ws://127.0.0.1:38765/?token=" + LocalBridgeService.LAB_TOKEN)) {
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
}

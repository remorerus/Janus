package com.remorerus.revisionbridgelab;

import android.app.Activity;
import android.content.Context;
import android.content.ContentProviderClient;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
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
    @Test public void test00BridgeLabReadsJanusDeviceMirrorSnapshot() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String permission = "com.ymid.wakeonlan.permission.READ_DEVICE_MIRROR";
        android.content.pm.ProviderInfo provider = context.getPackageManager()
                .resolveContentProvider("com.ymid.wakeonlan.devicemirror", 0);
        assertNotNull("Janus DeviceMirrorProvider is not installed or not discoverable", provider);
        assertEquals("Device mirror authority resolved to the wrong package",
                "com.ymid.wakeonlan", provider.packageName);
        assertTrue("Janus DeviceMirrorProvider must be exported", provider.exported);
        assertEquals("Janus provider must enforce the signature read permission",
                permission, provider.readPermission);
        assertEquals("Bridge Lab must hold Janus' signature permission",
                PackageManager.PERMISSION_GRANTED, context.checkSelfPermission(permission));

        Uri uri = Uri.parse("content://com.ymid.wakeonlan.devicemirror/devices");
        // Provider process startup includes JanusApplication and encrypted DB initialization.
        // Do not launch the UI (which may enter onboarding); let ContentResolver start the
        // exported provider directly and retry while Android publishes it.
        Bundle response = null;
        String lastProviderError = "provider_not_ready";
        long providerDeadline = System.currentTimeMillis() + 60000L;
        while (System.currentTimeMillis() < providerDeadline) {
            ContentProviderClient providerClient = null;
            try {
                providerClient = context.getContentResolver()
                        .acquireUnstableContentProviderClient(uri);
                if (providerClient == null) {
                    lastProviderError = "acquire_unstable_returned_null";
                } else {
                    Bundle candidate = providerClient.call("read_devices_snapshot", null, null);
                    if (candidate == null) {
                        lastProviderError = "provider_returned_null";
                    } else if (candidate.containsKey("error")) {
                        lastProviderError = candidate.getString("error", "provider_error");
                    } else if (candidate.getString("json") != null) {
                        response = candidate;
                        break;
                    } else {
                        lastProviderError = "snapshot_json_missing";
                    }
                }
            } catch (Exception unavailable) {
                lastProviderError = unavailable.getClass().getSimpleName() + ":"
                        + String.valueOf(unavailable.getMessage());
            } finally {
                if (providerClient != null) {
                    try { providerClient.close(); } catch (Exception ignored) {}
                }
            }
            Thread.sleep(500L);
        }
        assertNotNull("Janus DeviceMirrorProvider did not become ready: " + lastProviderError, response);

        String json = response.getString("json");
        assertNotNull("Janus provider did not return a JSON snapshot", json);
        org.json.JSONObject snapshot = new org.json.JSONObject(json);
        assertEquals("Janus", snapshot.optString("source"));
        assertEquals(1, snapshot.optInt("schemaVersion"));
        assertTrue("Janus snapshot timestamp is missing", snapshot.optLong("generatedAt") > 0L);
        assertNotNull("Janus snapshot has no devices array", snapshot.optJSONArray("devices"));
    }

    @Test public void test03WebsocketRejectsCommandMessagesAndAcceptsOnlyWidgetProtocol() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Intent service = new Intent(context, LocalBridgeService.class).setAction(LocalBridgeService.ACTION_START);
        startBridgeService(context, service);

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
            stopBridgeServiceAndWait(context, service);
        }
    }
    @Test public void test01ServiceRestartsWebSocketAfterPortConflictIsReleased() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Intent service = new Intent(context, LocalBridgeService.class)
                .setAction(LocalBridgeService.ACTION_START);
        // Start the service directly from the instrumentation context. Do not
        // launch MainActivity: AndroidJUnitRunner shares the target app process,
        // and finishing a UI Activity between tests can tear down that process.
        startBridgeService(context, service);
        stopBridgeServiceAndWait(context, service);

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
        assertTrue("Bridge Lab did not recover its WebSocket listener after the port became free",
                recovered);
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
        Intent service = new Intent(context, LocalBridgeService.class).setAction(LocalBridgeService.ACTION_START);
        startBridgeService(context, service);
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
            stopBridgeServiceAndWait(context, service);
        }
    }

    @Test public void test02DashboardAndPingEndpointsNeverProxyToExternalServices() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Intent service = new Intent(context, LocalBridgeService.class)
                .setAction(LocalBridgeService.ACTION_START);
        startBridgeService(context, service);
        try {
            assertTrue("Bridge Lab HTTP listener did not start", waitForHttpHealth());
            for (String path : new String[]{"/dashboard/status", "/ping/history"}) {
                HttpURLConnection connection = (HttpURLConnection)
                        new URL("http://127.0.0.1:38764" + path).openConnection();
                connection.setConnectTimeout(1500);
                connection.setReadTimeout(2000);
                try {
                    int status = connection.getResponseCode();
                    assertTrue("endpoint must stay local and return either a live mirror or an unavailable status: "
                                    + path + " status=" + status,
                            status == 200 || status == 503);
                    String body;
                    java.io.InputStream responseStream = status >= 400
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
                    if (status == 200) {
                        assertTrue(json.toString(), json.optBoolean("ok"));
                        assertNotNull("live endpoint must contain a devices array: " + path,
                                json.optJSONArray("devices"));
                    } else {
                        assertFalse(json.toString(), json.optBoolean("ok"));
                        assertEquals("janus_unavailable_no_cached_snapshot", json.optString("error"));
                        assertTrue("unavailable response must expose the sync failure", json.has("lastSyncError"));
                    }
                } finally {
                    connection.disconnect();
                }
            }
        } finally {
            stopBridgeServiceAndWait(context, service);
        }
    }

    private static void startBridgeService(Context context, Intent service) throws Exception {
        context.startForegroundService(service);
        assertTrue("Bridge Lab HTTP listener did not start", waitForHttpHealth());
    }

    private static boolean waitForHttpHealth() throws Exception {
        long deadline = System.currentTimeMillis() + 20000L;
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
}

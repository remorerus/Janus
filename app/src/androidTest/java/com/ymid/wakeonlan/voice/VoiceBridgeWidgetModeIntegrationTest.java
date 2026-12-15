package com.ymid.wakeonlan.voice;

import android.content.Context;
import android.os.ParcelFileDescriptor;
import android.app.UiAutomation;

import java.io.FileInputStream;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public final class VoiceBridgeWidgetModeIntegrationTest {
    private static final String ACCESSIBILITY_COMPONENT =
            "com.ymid.wakeonlan/com.ymid.wakeonlan.voice.VoiceBridgeAccessibilityService";
    private static final String VOICE_BASE = "http://127.0.0.1:38761";
    private static final String LAB_BASE = "http://127.0.0.1:38764";

    @Test public void testVoiceBridgeEnablesStableWidgetChainAndFullyStopsIt() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String token = VoiceBridgeAccessibilityService.getOrCreateAccessToken(context);
        setAccessibilityEnabled(ACCESSIBILITY_COMPONENT);
        try {
            JSONObject voiceHealth = waitForJson(VOICE_BASE + "/health", 15000L);
            assertTrue("Voice Bridge did not bind to Android Accessibility: " + voiceHealth,
                    voiceHealth.optBoolean("accessibilityConnected"));

            assertEquals("widget mode endpoint must reject requests without the RE:Vision token",
                    401, postWidgetModeWithoutToken(true));
            assertFalse("unauthorized widget request must not start Bridge Lab", isPortOpen(38764));

            JSONObject enabled = postWidgetMode(token, true);
            assertTrue("Voice Bridge did not confirm widgets_enable: " + enabled,
                    enabled.optBoolean("ok"));
            assertTrue(enabled.toString(), enabled.optBoolean("enabled"));
            assertTrue("Voice Bridge must wait for WebSocket readiness: " + enabled,
                    enabled.optBoolean("webSocketReady"));
            assertTrue("Voice Bridge must wait for a fresh Janus mirror: " + enabled,
                    enabled.optBoolean("mirrorReady"));

            JSONObject labHealth = waitForJson(LAB_BASE + "/health", 5000L);
            assertTrue("Bridge Lab health is not ready: " + labHealth, labHealth.optBoolean("ok"));
            assertTrue(labHealth.toString(), labHealth.optBoolean("widgetMode"));
            assertTrue(labHealth.toString(), labHealth.optBoolean("widgetClientsEnabled"));
            assertTrue(labHealth.toString(), labHealth.optBoolean("providerLeaseReady"));
            assertTrue(labHealth.toString(), labHealth.optBoolean("mirrorReady"));

            JSONObject dashboard = getJson(LAB_BASE + "/dashboard/status");
            assertTrue("Dashboard snapshot is not confirmed: " + dashboard, dashboard.optBoolean("ok"));
            assertEquals("Janus", dashboard.optString("source"));
            assertNotNull(dashboard.optJSONArray("devices"));

            JSONObject history = getJson(LAB_BASE + "/ping/history");
            assertTrue("Ping history is not ready: " + history, history.optBoolean("ok"));
            assertEquals("BridgeLab", history.optString("source"));
            assertNotNull(history.optJSONArray("devices"));

            long stableUntil = System.currentTimeMillis() + 15000L;
            while (System.currentTimeMillis() < stableUntil) {
                JSONObject health = getJson(LAB_BASE + "/health");
                assertTrue("Bridge Lab lost readiness during stability window: " + health,
                        health.optBoolean("ok"));
                assertTrue(health.toString(), health.optBoolean("webSocketReady"));
                assertTrue(health.toString(), health.optBoolean("mirrorReady"));
                Thread.sleep(1000L);
            }

            JSONObject disabled = postWidgetMode(token, false);
            assertTrue("Voice Bridge did not confirm widgets_disable: " + disabled,
                    disabled.optBoolean("ok"));
            assertFalse(disabled.toString(), disabled.optBoolean("enabled"));
            assertTrue(disabled.toString(), disabled.optBoolean("bridgeLabStopped"));
            assertTrue(disabled.toString(), disabled.optBoolean("widgetPollingStopped"));

            assertTrue("Bridge Lab HTTP/WebSocket ports remained open after widgets_disable",
                    waitForPortsClosed(10000L));
        } finally {
            // Ensure a failed assertion cannot leave a foreground service or test-only
            // Accessibility binding running on the emulator.
            try { postWidgetMode(token, false); } catch (Exception ignored) {}
            // Accessibility is reset by the outer CI shell after this instrumentation
            // process exits. Reconnecting UiAutomation here would disable the service
            // before Android has completed the lifecycle assertions.
        }
    }

    private static int postWidgetModeWithoutToken(boolean enabled) throws Exception {
        HttpURLConnection connection = (HttpURLConnection)
                new URL(VOICE_BASE + "/widgets/mode").openConnection();
        connection.setRequestMethod("POST");
        connection.setConnectTimeout(2000);
        connection.setReadTimeout(3000);
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", "application/json");
        byte[] body = new JSONObject().put("enabled", enabled).toString()
                .getBytes(StandardCharsets.UTF_8);
        connection.setFixedLengthStreamingMode(body.length);
        try {
            try (OutputStream output = connection.getOutputStream()) { output.write(body); }
            return connection.getResponseCode();
        } finally {
            connection.disconnect();
        }
    }

    private static JSONObject postWidgetMode(String token, boolean enabled) throws Exception {
        HttpURLConnection connection = (HttpURLConnection)
                new URL(VOICE_BASE + "/widgets/mode").openConnection();
        connection.setRequestMethod("POST");
        connection.setConnectTimeout(2000);
        connection.setReadTimeout(30000);
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", "application/json");
        connection.setRequestProperty("X-Revision-Token", token);
        byte[] body = new JSONObject().put("enabled", enabled).toString()
                .getBytes(StandardCharsets.UTF_8);
        connection.setFixedLengthStreamingMode(body.length);
        try {
            try (OutputStream output = connection.getOutputStream()) { output.write(body); }
            int code = connection.getResponseCode();
            String response = readBody(code >= 400 ? connection.getErrorStream() : connection.getInputStream());
            assertEquals("Voice Bridge /widgets/mode returned HTTP " + code + ": " + response,
                    200, code);
            return new JSONObject(response);
        } finally {
            connection.disconnect();
        }
    }

    private static JSONObject waitForJson(String url, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        Exception last = null;
        while (System.currentTimeMillis() < deadline) {
            try { return getJson(url); }
            catch (Exception error) { last = error; Thread.sleep(250L); }
        }
        throw new AssertionError("Timed out waiting for " + url, last);
    }

    private static JSONObject getJson(String url) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(1000);
        connection.setReadTimeout(2000);
        try {
            int code = connection.getResponseCode();
            String body = readBody(code >= 400 ? connection.getErrorStream() : connection.getInputStream());
            assertEquals("GET " + url + " returned HTTP " + code + ": " + body, 200, code);
            return new JSONObject(body);
        } finally {
            connection.disconnect();
        }
    }

    private static String readBody(InputStream input) throws Exception {
        if (input == null) return "";
        try (InputStream stream = input; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[2048];
            int count;
            while ((count = stream.read(buffer)) != -1) output.write(buffer, 0, count);
            return new String(output.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static boolean waitForPortsClosed(long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (!isPortOpen(38764) && !isPortOpen(38765)) return true;
            Thread.sleep(200L);
        }
        return false;
    }

    private static boolean isPortOpen(int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 250);
            return true;
        } catch (Exception closed) {
            return false;
        }
    }

    private static void setAccessibilityEnabled(String component) throws Exception {
        String value = component == null || component.isEmpty() ? "" : component;
        String command = "settings put secure enabled_accessibility_services "
                + (value.isEmpty() ? "''" : value)
                + " && settings put secure accessibility_enabled " + (value.isEmpty() ? "0" : "1");
        UiAutomation automation = InstrumentationRegistry.getInstrumentation().getUiAutomation(
                UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES);
        ParcelFileDescriptor descriptor = automation.executeShellCommand(command);
        if (descriptor != null) {
            // Drain stdout so the shell command has actually completed before we
            // release UiAutomation's accessibility override.
            try (FileInputStream output = new FileInputStream(descriptor.getFileDescriptor())) {
                byte[] buffer = new byte[1024];
                while (output.read(buffer) != -1) { /* drain */ }
            } finally {
                descriptor.close();
            }
        }
        // Keep UiAutomation connected, but explicitly tell Android not to suppress
        // ordinary AccessibilityServices. This lets the real VoiceBridge service
        // bind while the instrumentation test remains active.
        Thread.sleep(3000L);
    }
}

package com.ymid.wakeonlan.voice;

import android.content.ComponentName;
import android.content.Context;
import android.os.ParcelFileDescriptor;
import android.provider.Settings;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.URL;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public final class VoiceBridgeEmulatorTest {
    private Context context;
    private String previousServices;
    private int previousAccessibilityEnabled;

    @Before public void enableEmbeddedAccessibilityService() throws Exception {
        context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        previousServices = Settings.Secure.getString(
                context.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        previousAccessibilityEnabled = Settings.Secure.getInt(
                context.getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, 0);
        setAccessibilityEnabled(true);
        JSONObject health = waitForJson("http://127.0.0.1:38761/health", 20000L);
        assertTrue(health.toString(), health.optBoolean("accessibilityEnabled"));
        assertTrue(health.toString(), health.optBoolean("accessibilityConnected"));
        assertTrue(health.toString(), health.optBoolean("mainServerRunning"));
    }

    @After public void restoreAccessibilitySettings() throws Exception {
        if (context == null) return;
        String component = new ComponentName(
                context, VoiceBridgeAccessibilityService.class).flattenToString();
        String services = previousServices == null ? "" : previousServices;
        shell("settings put secure enabled_accessibility_services " + quote(services));
        shell("settings put secure accessibility_enabled " + previousAccessibilityEnabled);
    }

    @Test public void recoveryEndpointAndMainVoiceBridgeAreBothLive() throws Exception {
        VoiceBridgeRecoveryService.start(context);
        JSONObject recovery = waitForJson("http://127.0.0.1:38762/health", 20000L);
        assertTrue(recovery.toString(), recovery.optBoolean("ok"));
        assertTrue(recovery.toString(), recovery.optBoolean("accessibilityEnabled"));
        assertTrue(recovery.toString(), recovery.optBoolean("accessibilityConnected"));
        assertTrue(recovery.toString(), recovery.optBoolean("mainServerRunning"));
        assertTrue(recovery.toString(), recovery.optBoolean("recoveryServerRunning"));
    }

    @Test public void appOpenIsExplicitAndRequiresThePairingToken() throws Exception {
        HttpResult denied = post("/app/open", null, "emulator-test", "unauthorized-open");
        assertEquals("An unauthenticated caller must not open RE:Vision UI",
                401, denied.status);

        String token = VoiceBridgeAccessibilityService.getOrCreateAccessToken(context);
        HttpResult opened = post("/app/open", token, "emulator-test", "authorized-open");
        assertEquals(opened.body, 200, opened.status);
        JSONObject response = new JSONObject(opened.body);
        assertTrue(opened.body, response.optBoolean("ok"));
        assertTrue(opened.body, response.optBoolean("opened"));
        assertEquals("emulator-test", response.optString("client"));
        assertEquals("authorized-open", response.optString("requestId"));
    }

    @Test public void embeddedHttpListenerRecoversAfterTemporaryPortConflict() throws Exception {
        setAccessibilityEnabled(false);
        waitForPortClosed(10000L);

        ServerSocket blocker = new ServerSocket(38761, 4,
                java.net.InetAddress.getByName("127.0.0.1"));
        try {
            setAccessibilityEnabled(true);
            Thread.sleep(2500L);
        } finally {
            blocker.close();
        }

        JSONObject health = waitForJson("http://127.0.0.1:38761/health", 20000L);
        assertTrue(health.toString(), health.optBoolean("ok"));
        assertTrue(health.toString(), health.optBoolean("accessibilityConnected"));
        assertTrue(health.toString(), health.optBoolean("mainServerRunning"));
    }

    private void setAccessibilityEnabled(boolean enabled) throws Exception {
        String component = new ComponentName(
                context, VoiceBridgeAccessibilityService.class).flattenToString();
        if (enabled) {
            shell("settings put secure enabled_accessibility_services " + quote(component));
            shell("settings put secure accessibility_enabled 1");
        } else {
            shell("settings put secure enabled_accessibility_services ''");
            shell("settings put secure accessibility_enabled 0");
        }
    }

    private void shell(String command) throws Exception {
        ParcelFileDescriptor descriptor = InstrumentationRegistry.getInstrumentation()
                .getUiAutomation().executeShellCommand(command);
        try (FileInputStream input = new FileInputStream(descriptor.getFileDescriptor())) {
            byte[] buffer = new byte[512];
            while (input.read(buffer) != -1) { /* drain shell output */ }
        } finally {
            descriptor.close();
        }
    }

    private static String quote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private static JSONObject waitForJson(String url, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        Exception last = null;
        while (System.currentTimeMillis() < deadline) {
            try {
                HttpResult result = request(url, null, null, null);
                if (result.status == 200) return new JSONObject(result.body);
                last = new IllegalStateException("HTTP " + result.status + ": " + result.body);
            } catch (Exception failure) {
                last = failure;
            }
            Thread.sleep(250L);
        }
        throw new AssertionError("Timed out waiting for " + url, last);
    }

    private static void waitForPortClosed(long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            try {
                HttpResult result = request("http://127.0.0.1:38761/health", null, null, null);
                if (result.status < 0) return;
            } catch (Exception expected) {
                return;
            }
            Thread.sleep(200L);
        }
        throw new AssertionError("Voice Bridge listener did not stop after Accessibility was disabled");
    }

    private static HttpResult post(String path, String token, String client, String requestId)
            throws Exception {
        return request("http://127.0.0.1:38761" + path, token, client, requestId);
    }

    private static HttpResult request(String url, String token, String client, String requestId)
            throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        try {
            connection.setConnectTimeout(1500);
            connection.setReadTimeout(3000);
            if (token != null) connection.setRequestProperty("X-Revision-Token", token);
            if (client != null) connection.setRequestProperty("X-Revision-Client", client);
            if (requestId != null) connection.setRequestProperty("X-Revision-Request-Id", requestId);
            if (url.endsWith("/app/open")) {
                connection.setRequestMethod("POST");
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Length", "0");
                connection.getOutputStream().close();
            }
            int status = connection.getResponseCode();
            java.io.InputStream stream = status >= 400
                    ? connection.getErrorStream() : connection.getInputStream();
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            if (stream != null) {
                byte[] buffer = new byte[1024];
                int count;
                while ((count = stream.read(buffer)) != -1) output.write(buffer, 0, count);
                stream.close();
            }
            return new HttpResult(status, new String(output.toByteArray(), StandardCharsets.UTF_8));
        } finally {
            connection.disconnect();
        }
    }

    private static final class HttpResult {
        final int status;
        final String body;
        HttpResult(int status, String body) {
            this.status = status;
            this.body = body;
        }
    }
}

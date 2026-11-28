package com.remorerus.revisionbridgelab;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ServerHandshake;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.net.URI;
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
                    "ws://127.0.0.1:38763/bridge?token=" + LocalBridgeService.LAB_TOKEN)) {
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
                "ws://127.0.0.1:38763/bridge?token=" + LocalBridgeService.LAB_TOKEN)) {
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
        } finally {
            client.close();
            context.stopService(service);
            InstrumentationRegistry.getInstrumentation().runOnMainSync(activity::finish);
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

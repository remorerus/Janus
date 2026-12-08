package com.remorerus.revisionbridgelab;

import android.content.ContentResolver;
import android.content.Context;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.ymid.wakeonlan.ping.Ping;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Mirrors Janus' SQLCipher-backed device registry through its signature-protected
 * read-only ContentProvider. Bridge Lab owns ping measurements and their history.
 * No database file, SQLCipher key, SSH credential or command interface crosses the boundary.
 */
final class WidgetDeviceMonitor {
    private static final String TAG = "RevisionBridgeLab";
    private static final Uri DEVICES_URI =
            Uri.parse("content://com.ymid.wakeonlan.devicemirror/devices");
    private static final String PREFS = "bridge_lab_widget_mirror";
    private static final String KEY_SNAPSHOT = "device_snapshot";
    private static final String KEY_HISTORY = "ping_history";
    private static final String KEY_LAST_SYNC = "last_sync_at";
    private static final int HISTORY_LIMIT = 24;
    private static final long SYNC_INTERVAL_SECONDS = 60L;
    private static final long PING_INTERVAL_SECONDS = 30L;

    private final Context context;
    private final ContentResolver resolver;
    private final android.content.SharedPreferences prefs;
    private final ScheduledExecutorService worker = Executors.newScheduledThreadPool(2);
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final Object lock = new Object();
    private volatile JSONObject snapshot;
    private volatile String syncState = "unavailable";
    private volatile long lastSyncAt;
    private ContentObserver observer;

    WidgetDeviceMonitor(Context context) {
        this.context = context.getApplicationContext();
        this.resolver = this.context.getContentResolver();
        this.prefs = this.context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        this.lastSyncAt = prefs.getLong(KEY_LAST_SYNC, 0L);
        String cached = prefs.getString(KEY_SNAPSHOT, null);
        if (cached != null) {
            try {
                this.snapshot = new JSONObject(cached);
                this.syncState = "stale";
            } catch (Exception ignored) {
                this.snapshot = null;
            }
        }
    }

    void start() {
        if (!started.compareAndSet(false, true)) return;
        observer = new ContentObserver(new Handler(Looper.getMainLooper())) {
            @Override public void onChange(boolean selfChange, Uri uri) {
                worker.execute(WidgetDeviceMonitor.this::refreshFromJanus);
            }
        };
        try {
            resolver.registerContentObserver(DEVICES_URI, false, observer);
        } catch (RuntimeException error) {
            Log.w(TAG, "Cannot register Janus device mirror observer", error);
        }
        worker.execute(this::refreshFromJanus);
        worker.scheduleWithFixedDelay(this::refreshFromJanus,
                SYNC_INTERVAL_SECONDS, SYNC_INTERVAL_SECONDS, TimeUnit.SECONDS);
        worker.scheduleWithFixedDelay(this::pingCurrentDevices,
                5L, PING_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    void stop() {
        if (!started.compareAndSet(true, false)) return;
        if (observer != null) {
            try { resolver.unregisterContentObserver(observer); }
            catch (RuntimeException ignored) {}
            observer = null;
        }
        worker.shutdownNow();
    }

    private void refreshFromJanus() {
        if (!started.get()) return;
        try {
            Bundle response = resolver.call(DEVICES_URI, "read_devices_snapshot", null, null);
            String raw = response == null ? null : response.getString("json");
            if (raw == null || raw.isEmpty()) {
                String error = response == null ? "empty_provider_response" : response.getString("error", "empty_snapshot");
                throw new IllegalStateException(error);
            }
            JSONObject next = new JSONObject(raw);
            JSONArray devices = next.optJSONArray("devices");
            if (devices == null) throw new IllegalStateException("invalid_device_snapshot");

            synchronized (lock) {
                snapshot = next;
                lastSyncAt = System.currentTimeMillis();
                syncState = "connected";
                prefs.edit()
                        .putString(KEY_SNAPSHOT, next.toString())
                        .putLong(KEY_LAST_SYNC, lastSyncAt)
                        .apply();
                pruneRemovedDevicesLocked(devices);
            }
            BridgeDiag.log("DEVICE_MIRROR_SYNC", "ok=true count=" + devices.length());
        } catch (Exception error) {
            syncState = snapshot == null ? "unavailable" : "stale";
            BridgeDiag.log("DEVICE_MIRROR_SYNC_ERROR", error.getClass().getSimpleName());
            Log.w(TAG, "Janus device mirror unavailable; retaining last snapshot", error);
        }
    }

    private void pruneRemovedDevicesLocked(JSONArray activeDevices) {
        Set<String> activeIds = new HashSet<>();
        for (int i = 0; i < activeDevices.length(); i++) {
            JSONObject device = activeDevices.optJSONObject(i);
            if (device != null) activeIds.add(String.valueOf(device.optInt("id", -1)));
        }
        JSONObject history = readHistoryLocked();
        JSONArray keys = history.names();
        if (keys == null) keys = new JSONArray();
        for (int i = 0; i < keys.length(); i++) {
            String key = keys.optString(i);
            if (!activeIds.contains(key)) history.remove(key);
        }
        prefs.edit().putString(KEY_HISTORY, history.toString()).apply();
    }

    private void pingCurrentDevices() {
        if (!started.get()) return;
        JSONObject current = snapshot;
        if (current == null) return;
        JSONArray devices = current.optJSONArray("devices");
        if (devices == null) return;
        for (int i = 0; i < devices.length() && started.get(); i++) {
            JSONObject device = devices.optJSONObject(i);
            if (device == null) continue;
            int id = device.optInt("id", -1);
            String address = device.optString("monitorAddress", "").trim();
            if (id < 0 || address.isEmpty()) {
                appendMeasurement(id, "no_target", null, -1);
                continue;
            }
            probe(device);
        }
    }

    private void probe(JSONObject device) {
        int deviceId = device.optInt("id", -1);
        String address = device.optString("monitorAddress", "").trim();
        AtomicReference<String> state = new AtomicReference<>("error");
        AtomicReference<Long> latency = new AtomicReference<>(null);
        int sshState = probeSsh(device);
        try {
            InetAddress target = InetAddress.getByName(address);
            Ping ping = new Ping(target, new Ping.PingListener() {
                @Override public void onPing(long timeMs) {
                    if (timeMs >= 0L) {
                        state.set("ok");
                        latency.set(timeMs);
                    } else {
                        state.set("timeout");
                    }
                }
                @Override public void onPingException(Exception error) {
                    state.set("error");
                }
            });
            ping.setTimeoutMs(1200);
            ping.run();
        } catch (Exception error) {
            state.set("error");
        }
        appendMeasurement(deviceId, state.get(), latency.get(), sshState);
    }

    /** 2 means the SSH TCP port is open; authentication is deliberately not attempted. */
    private int probeSsh(JSONObject device) {
        if (!device.optBoolean("sshConfigured", false)) return -1;
        String host = device.optString("sshAddress", "").trim();
        int port = device.optInt("sshPort", 22);
        if (host.isEmpty() || port < 1 || port > 65535) return -1;
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), 800);
            return 2;
        } catch (Exception ignored) {
            return 0;
        }
    }

    private void appendMeasurement(int deviceId, String state, Long latencyMs, int sshState) {
        if (deviceId < 0) return;
        synchronized (lock) {
            JSONObject history = readHistoryLocked();
            String key = String.valueOf(deviceId);
            JSONArray samples = history.optJSONArray(key);
            if (samples == null) samples = new JSONArray();
            JSONObject sample = new JSONObject();
            try {
                sample.put("at", System.currentTimeMillis());
                sample.put("state", state);
                sample.put("latencyMs", latencyMs == null ? JSONObject.NULL : latencyMs);
                sample.put("ssh", sshState);
                samples.put(sample);
                while (samples.length() > HISTORY_LIMIT) samples.remove(0);
                history.put(key, samples);
                prefs.edit().putString(KEY_HISTORY, history.toString()).apply();
            } catch (Exception error) {
                Log.w(TAG, "Unable to persist ping history", error);
            }
        }
    }

    private JSONObject readHistoryLocked() {
        try {
            return new JSONObject(prefs.getString(KEY_HISTORY, "{}"));
        } catch (Exception ignored) {
            return new JSONObject();
        }
    }

    JSONObject dashboardStatus() {
        JSONObject result = new JSONObject();
        JSONObject current = snapshot;
        try {
            result.put("ok", current != null);
            result.put("service", "RevisionBridgeLab");
            result.put("source", "Janus");
            result.put("syncState", syncState);
            result.put("lastSyncAt", lastSyncAt);
            result.put("error", current == null ? "janus_unavailable_no_cached_snapshot" : JSONObject.NULL);
            JSONArray devices = current == null ? new JSONArray() : current.optJSONArray("devices");
            if (devices == null) devices = new JSONArray();
            JSONArray output = new JSONArray();
            synchronized (lock) {
                JSONObject history = readHistoryLocked();
                for (int i = 0; i < devices.length(); i++) {
                    JSONObject source = devices.optJSONObject(i);
                    if (source == null) continue;
                    JSONObject item = new JSONObject(source.toString());
                    JSONArray samples = history.optJSONArray(String.valueOf(item.optInt("id", -1)));
                    JSONObject latest = samples == null || samples.length() == 0
                            ? null : samples.optJSONObject(samples.length() - 1);
                    String pingState = latest == null ? "not_checked" : latest.optString("state", "unknown");
                    item.put("pingState", pingState);
                    item.put("online", "ok".equals(pingState));
                    item.put("pingMs", latest == null ? JSONObject.NULL : latest.opt("latencyMs"));
                    item.put("lastPingAt", latest == null ? JSONObject.NULL : latest.opt("at"));
                    item.put("ssh", latest == null ? -1 : latest.optInt("ssh", -1));
                    output.put(item);
                }
            }
            result.put("devices", output);
            result.put("deviceCount", output.length());
        } catch (Exception error) {
            return error("dashboard_serialization_failed");
        }
        return result;
    }

    JSONObject pingHistory() {
        JSONObject result = new JSONObject();
        JSONObject current = snapshot;
        try {
            result.put("ok", current != null);
            result.put("service", "RevisionBridgeLab");
            result.put("source", "BridgeLab");
            if (current == null) result.put("error", "janus_unavailable_no_cached_snapshot");
            result.put("syncState", syncState);
            result.put("lastSyncAt", lastSyncAt);
            JSONArray devices = current == null ? new JSONArray() : current.optJSONArray("devices");
            if (devices == null) devices = new JSONArray();
            JSONArray deviceHistory = new JSONArray();
            JSONArray flatHistory = new JSONArray();
            synchronized (lock) {
                JSONObject history = readHistoryLocked();
                for (int i = 0; i < devices.length(); i++) {
                    JSONObject device = devices.optJSONObject(i);
                    if (device == null) continue;
                    String id = String.valueOf(device.optInt("id", -1));
                    JSONArray samples = history.optJSONArray(id);
                    if (samples == null) samples = new JSONArray();
                    JSONObject entry = new JSONObject();
                    entry.put("id", device.optInt("id", -1));
                    entry.put("deviceId", device.optInt("id", -1));
                    entry.put("name", device.optString("name", ""));
                    entry.put("measurements", new JSONArray(samples.toString()));
                    JSONArray samplesMs = new JSONArray();
                    String latestState = "unknown";
                    for (int sampleIndex = 0; sampleIndex < samples.length(); sampleIndex++) {
                        JSONObject sample = samples.optJSONObject(sampleIndex);
                        if (sample == null) continue;
                        latestState = sample.optString("state", "unknown");
                        if (!sample.isNull("latencyMs")) samplesMs.put(sample.optLong("latencyMs"));
                    }
                    entry.put("samplesMs", samplesMs);
                    entry.put("state", "ok".equals(latestState) ? "online"
                            : ("unknown".equals(latestState) ? "unknown" : "offline"));
                    deviceHistory.put(entry);
                    for (int n = 0; n < samples.length(); n++) {
                        JSONObject sample = samples.optJSONObject(n);
                        if (sample == null) continue;
                        JSONObject flat = new JSONObject(sample.toString());
                        flat.put("deviceId", device.optInt("id", -1));
                        flat.put("deviceName", device.optString("name", ""));
                        flatHistory.put(flat);
                    }
                }
            }
            result.put("devices", deviceHistory);
            result.put("history", flatHistory);
            result.put("measurementCount", flatHistory.length());
        } catch (Exception error) {
            return error("ping_history_serialization_failed");
        }
        return result;
    }

    private JSONObject error(String code) {
        JSONObject result = new JSONObject();
        try {
            result.put("ok", false);
            result.put("service", "RevisionBridgeLab");
            result.put("source", "BridgeLab");
            result.put("error", code);
            result.put("syncState", syncState);
            result.put("lastSyncAt", lastSyncAt);
            result.put("devices", new JSONArray());
        } catch (Exception ignored) {}
        return result;
    }
}

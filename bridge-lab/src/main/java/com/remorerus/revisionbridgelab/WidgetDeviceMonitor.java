package com.remorerus.revisionbridgelab;

import android.content.ContentResolver;
import android.content.ContentProviderClient;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.RouteInfo;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.ymid.wakeonlan.ping.Ping;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.InetAddress;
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
    private static final long PING_INTERVAL_SECONDS = 15L;
    // A previous successful ping must not keep a powered-off device online indefinitely.
    private static final long PING_STALE_AFTER_MS = TimeUnit.SECONDS.toMillis(60L);

    private final Context context;
    private final ContentResolver resolver;
    private final android.content.SharedPreferences prefs;
    private final ScheduledExecutorService worker = Executors.newScheduledThreadPool(2);
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final Object lock = new Object();
    private volatile JSONObject snapshot;
    private volatile String syncState = "unavailable";
    private volatile long lastSyncAt;
    private volatile String lastSyncError = "";
    private final AtomicBoolean retryScheduled = new AtomicBoolean(false);
    private final AtomicBoolean syncInProgress = new AtomicBoolean(false);
    private volatile long retryDelayMs = 5000L;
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
        // Do not make ContentResolver registration part of Service.onCreate().
        // On cold boot the system_server/provider manager may be busy publishing Janus;
        // keep Bridge Lab's local HTTP/WebSocket listeners independent of that work.
        worker.execute(() -> {
            try {
                resolver.registerContentObserver(DEVICES_URI, false, observer);
            } catch (RuntimeException error) {
                Log.w(TAG, "Cannot register Janus device mirror observer", error);
            }
        });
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
        if (!started.get() || !syncInProgress.compareAndSet(false, true)) return;
        try {
            if (android.os.Build.VERSION.SDK_INT >= 23
                    && context.checkSelfPermission("com.ymid.wakeonlan.permission.READ_DEVICE_MIRROR")
                    != PackageManager.PERMISSION_GRANTED) {
                throw new SecurityException("missing_READ_DEVICE_MIRROR_permission");
            }
            Bundle response = callJanusProvider("read_devices_snapshot", null, null);
            if (response != null && response.containsKey("error")) {
                throw new IllegalStateException("janus_provider_" + response.getString("error"));
            }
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
                lastSyncError = "";
                retryDelayMs = 5000L;
                prefs.edit()
                        .putString(KEY_SNAPSHOT, next.toString())
                        .putLong(KEY_LAST_SYNC, lastSyncAt)
                        .apply();
                pruneRemovedDevicesLocked(devices);
            }
            BridgeDiag.log("DEVICE_MIRROR_SYNC", "ok=true count=" + devices.length());
        } catch (Exception error) {
            syncState = snapshot == null ? "unavailable" : "stale";
            String detail = error.getClass().getSimpleName()
                    + (error.getMessage() == null ? "" : ":" + error.getMessage());
            if (detail.length() > 240) detail = detail.substring(0, 240);
            lastSyncError = detail;
            BridgeDiag.log("DEVICE_MIRROR_SYNC_ERROR", detail);
            Log.w(TAG, "Janus device mirror unavailable; retaining last snapshot", error);
            scheduleRetry();
        } finally {
            syncInProgress.set(false);
        }
    }

    /** Retry quickly after boot/provider/database readiness failures; back off to one minute. */
    private void scheduleRetry() {
        if (!started.get() || !retryScheduled.compareAndSet(false, true)) return;
        final long delay = retryDelayMs;
        retryDelayMs = Math.min(60000L, retryDelayMs * 2L);
        try {
            worker.schedule(() -> {
                retryScheduled.set(false);
                refreshFromJanus();
            }, delay, TimeUnit.MILLISECONDS);
        } catch (RuntimeException rejected) {
            retryScheduled.set(false);
            if (started.get()) Log.w(TAG, "Unable to schedule Janus mirror retry", rejected);
        }
    }

    /**
     * Use an unstable provider connection: if Janus is starting, restarting or dies
     * while publishing its SQLCipher-backed provider, Android must not kill Bridge Lab
     * as a dependent process. Every call reacquires the provider and handles failure
     * locally so the monitor can retain its cached snapshot and retry.
     */
    private Bundle callJanusProvider(String method, String argument, Bundle extras) throws Exception {
        ContentProviderClient client = resolver.acquireUnstableContentProviderClient(DEVICES_URI);
        if (client == null) throw new IllegalStateException("janus_provider_unavailable");
        try {
            return client.call(method, argument, extras);
        } finally {
            client.close();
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
        ConnectivityManager connectivity = (ConnectivityManager)
                context.getSystemService(Context.CONNECTIVITY_SERVICE);
        Network activeNetwork = null;
        LinkProperties activeLinks = null;
        try {
            activeNetwork = connectivity == null ? null : connectivity.getActiveNetwork();
            activeLinks = activeNetwork == null || connectivity == null
                    ? null : connectivity.getLinkProperties(activeNetwork);
        } catch (SecurityException error) {
            Log.w(TAG, "Cannot inspect active network routes; device probes will be marked unavailable", error);
        }
        for (int i = 0; i < devices.length() && started.get(); i++) {
            JSONObject device = devices.optJSONObject(i);
            if (device == null) continue;
            int id = device.optInt("id", -1);
            java.util.List<String> candidates = activeNetwork == null || activeLinks == null
                    ? new java.util.ArrayList<>()
                    : prioritizeForActiveRoutes(profileAddresses(device), activeLinks);
            if (id < 0 || candidates.isEmpty()) {
                appendMeasurement(id, "no_target", null, -1, probeAgent(device), null,
                        activeNetwork == null ? "" : activeNetwork.toString());
                continue;
            }
            probe(device, candidates, activeNetwork);
        }
    }

    /**
     * Build the target list from Janus' primary and additional named Wi-Fi profiles.
     * Profiles are metadata only; no credential-bearing fields are read or mirrored.
     */
    private java.util.List<String> profileAddresses(JSONObject device) {
        java.util.LinkedHashSet<String> addresses = new java.util.LinkedHashSet<>();
        addAddress(addresses, device.optString("statusIp", ""));
        if (addresses.isEmpty()) addAddress(addresses, device.optString("broadcastAddress", ""));
        JSONArray profiles = device.optJSONArray("networkProfiles");
        if (profiles == null) {
            String raw = device.optString("networkProfilesJson", "");
            try { if (!raw.isEmpty()) profiles = new JSONArray(raw); }
            catch (Exception ignored) { }
        }
        if (profiles != null) {
            for (int i = 0; i < profiles.length(); i++) {
                JSONObject profile = profiles.optJSONObject(i);
                if (profile == null) continue;
                String status = profile.optString("statusIp", "");
                String broadcast = profile.optString("broadcastAddress", "");
                addAddress(addresses, status.isEmpty() ? broadcast : status);
            }
        }
        // Keep the original snapshot field as a backward-compatible last resort.
        if (addresses.isEmpty()) addAddress(addresses, device.optString("monitorAddress", ""));
        return new java.util.ArrayList<>(addresses);
    }

    private void addAddress(java.util.Set<String> values, String address) {
        if (address == null) return;
        String value = address.trim();
        if (!value.isEmpty()) values.add(value);
    }

    /**
     * Only probe device addresses that belong to a specific subnet on Android's
     * currently active network. Do not fall back to addresses from saved, inactive
     * Wi-Fi profiles or to the default route: those can make an old endpoint appear online.
     */
    private java.util.List<String> prioritizeForActiveRoutes(
            java.util.List<String> candidates, LinkProperties properties) {
        java.util.List<String> matched = new java.util.ArrayList<>();
        if (candidates == null || candidates.isEmpty() || properties == null
                || properties.getRoutes() == null) return matched;
        final class Scored {
            final String host;
            final int prefix;
            final int index;
            Scored(String host, int prefix, int index) {
                this.host = host; this.prefix = prefix; this.index = index;
            }
        }
        java.util.List<Scored> scored = new java.util.ArrayList<>();
        for (int i = 0; i < candidates.size(); i++) {
            String host = candidates.get(i);
            int bestPrefix = -1;
            try {
                InetAddress target = InetAddress.getByName(host);
                for (RouteInfo route : properties.getRoutes()) {
                    if (route != null && route.getDestination() != null
                            && route.getDestination().getPrefixLength() > 0
                            && route.getDestination().contains(target)) {
                        bestPrefix = Math.max(bestPrefix,
                                route.getDestination().getPrefixLength());
                    }
                }
            } catch (Exception ignored) { }
            // Prefix 0 is only a default route and is not proof that this is
            // an endpoint on the currently connected local network.
            if (bestPrefix > 0) scored.add(new Scored(host, bestPrefix, i));
        }
        scored.sort((left, right) -> {
            int routeOrder = Integer.compare(right.prefix, left.prefix);
            return routeOrder != 0 ? routeOrder : Integer.compare(left.index, right.index);
        });
        for (Scored item : scored) matched.add(item.host);
        return matched;
    }

    private void probe(JSONObject device, java.util.List<String> candidates, Network activeNetwork) {
        int deviceId = device.optInt("id", -1);
        AtomicReference<String> state = new AtomicReference<>("error");
        AtomicReference<Long> latency = new AtomicReference<>(null);
        AtomicReference<String> activeAddress = new AtomicReference<>(null);
        int sshState = probeSsh(device, candidates);
        for (String address : candidates) {
            if (!started.get()) return;
            AtomicReference<String> candidateState = new AtomicReference<>("error");
            AtomicReference<Long> candidateLatency = new AtomicReference<>(null);
            try {
                InetAddress target = InetAddress.getByName(address);
                Ping ping = new Ping(target, new Ping.PingListener() {
                    @Override public void onPing(long timeMs) {
                        if (timeMs >= 0L) {
                            candidateState.set("ok");
                            candidateLatency.set(timeMs);
                        } else {
                            candidateState.set("timeout");
                        }
                    }
                    @Override public void onPingException(Exception error) {
                        candidateState.set("error");
                    }
                });
                ping.setTimeoutMs(1200);
                // Bind ICMP probing to Android's active network, just as RE:Vision does.
                if (activeNetwork != null) ping.setNetwork(activeNetwork);
                ping.run();
            } catch (Exception error) {
                candidateState.set("error");
            }
            if ("ok".equals(candidateState.get())) {
                state.set("ok");
                latency.set(candidateLatency.get());
                activeAddress.set(address);
                break;
            }
            if ("timeout".equals(candidateState.get())) state.set("timeout");
        }
        appendMeasurement(deviceId, state.get(), latency.get(), sshState, probeAgent(device), activeAddress.get(),
                activeNetwork == null ? "" : activeNetwork.toString());
    }

    /**
     * Ask Janus to run its existing SSHJ + Android Keystore authentication probe.
     * Only the integer result crosses the signature-protected provider boundary.
     * 1=authenticated, 2=TCP reachable but authentication failed, 0=unreachable,
     * -1=SSH credentials/key are not configured.
     */
    private int probeSsh(JSONObject device, java.util.List<String> candidates) {
        if (device == null) return -1;
        int deviceId = device.optInt("id", -1);
        if (deviceId < 0) return -1;
        try {
            Bundle extras = new Bundle();
            extras.putString("activeAddress",
                    candidates == null || candidates.isEmpty() ? "" : candidates.get(0));
            Bundle response = callJanusProvider("probe_ssh",
                    String.valueOf(deviceId), extras);
            if (response == null) return 0;
            return response.getInt("ssh", 0);
        } catch (Exception error) {
            Log.w(TAG, "Authenticated SSH status probe failed for device " + deviceId, error);
            return 0;
        }
    }

    /** Verify pairing through Janus' protected provider; no secret enters Bridge Lab. */
    private int probeAgent(JSONObject device) {
        if (device == null || !device.optBoolean("agentConfigured", false)) return -1;
        String agentId = device.optString("agentDeviceId", "").trim();
        if (agentId.isEmpty()) return -1;
        try {
            Bundle response = callJanusProvider("probe_windows_agent", agentId, null);
            return response == null ? 0 : response.getInt("agent", 0);
        } catch (Exception error) {
            Log.w(TAG, "Windows Agent status probe failed", error);
            return 0;
        }
    }

    private void appendMeasurement(int deviceId, String state, Long latencyMs, int sshState, int agentState,
                                    String activeAddress, String networkKey) {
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
                sample.put("activeAddress", activeAddress == null ? "" : activeAddress);
                sample.put("networkId", networkKey == null ? "" : networkKey);
                sample.put("ssh", sshState);
                sample.put("agent", agentState);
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
            result.put("lastSyncError", lastSyncError);
            result.put("error", current == null ? "janus_unavailable_no_cached_snapshot" : JSONObject.NULL);
            JSONArray devices = current == null ? new JSONArray() : current.optJSONArray("devices");
            if (devices == null) devices = new JSONArray();
            JSONArray output = new JSONArray();
            ConnectivityManager connectivity = (ConnectivityManager)
                    context.getSystemService(Context.CONNECTIVITY_SERVICE);
            Network currentActiveNetwork = null;
            try {
                currentActiveNetwork = connectivity == null ? null : connectivity.getActiveNetwork();
            } catch (SecurityException error) {
                Log.w(TAG, "Cannot verify the current active network for dashboard status", error);
            }
            String currentNetworkKey = currentActiveNetwork == null ? "" : currentActiveNetwork.toString();
            synchronized (lock) {
                JSONObject history = readHistoryLocked();
                for (int i = 0; i < devices.length(); i++) {
                    JSONObject source = devices.optJSONObject(i);
                    if (source == null) continue;
                    JSONObject item = new JSONObject(source.toString());
                    JSONArray samples = history.optJSONArray(String.valueOf(item.optInt("id", -1)));
                    JSONObject latest = samples == null || samples.length() == 0
                            ? null : samples.optJSONObject(samples.length() - 1);
                    long latestAt = latest == null ? 0L : latest.optLong("at", 0L);
                    boolean fresh = latest != null && latestAt > 0L
                            && System.currentTimeMillis() - latestAt <= PING_STALE_AFTER_MS;
                    String pingState = latest == null ? "not_checked" : latest.optString("state", "unknown");
                    boolean sameNetwork = latest != null && !currentNetworkKey.isEmpty()
                            && currentNetworkKey.equals(latest.optString("networkId", ""));
                    boolean online = fresh && sameNetwork && "ok".equals(pingState)
                            && !latest.optString("activeAddress", "").isEmpty();
                    item.put("pingState", fresh ? pingState : "stale");
                    item.put("online", online);
                    // The live IP is the exact endpoint that answered on the active network.
                    // Never expose the saved/configured address as a current connection.
                    item.put("ip", online ? latest.optString("activeAddress", "") : "");
                    item.put("ipCurrent", online && !latest.optString("activeAddress", "").isEmpty());
                    item.put("addressSource", online ? "active_ping" : "none");
                    item.put("pingMs", latest == null ? JSONObject.NULL : latest.opt("latencyMs"));
                    item.put("lastPingAt", latest == null ? JSONObject.NULL : latest.opt("at"));
                    item.put("ssh", latest == null ? -1 : latest.optInt("ssh", -1));
                    item.put("agent", latest == null ? -1 : latest.optInt("agent", -1));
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
            result.put("lastSyncError", lastSyncError);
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
                    long latestAt = 0L;
                    for (int sampleIndex = 0; sampleIndex < samples.length(); sampleIndex++) {
                        JSONObject sample = samples.optJSONObject(sampleIndex);
                        if (sample == null) continue;
                        latestState = sample.optString("state", "unknown");
                        latestAt = sample.optLong("at", 0L);
                        if (!sample.isNull("latencyMs")) samplesMs.put(sample.optLong("latencyMs"));
                    }
                    entry.put("samplesMs", samplesMs);
                    boolean fresh = latestAt > 0L
                            && System.currentTimeMillis() - latestAt <= PING_STALE_AFTER_MS;
                    entry.put("state", fresh && "ok".equals(latestState) ? "online"
                            : ("unknown".equals(latestState) && !fresh ? "unknown" : "offline"));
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
            result.put("lastSyncError", lastSyncError);
            result.put("devices", new JSONArray());
        } catch (Exception ignored) {}
        return result;
    }
}

package com.remorerus.revisionbridgelab;

import android.content.ContentResolver;
import android.content.Context;
import android.database.ContentObserver;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.LinkAddress;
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
    // A previous successful ping/Agent response must not keep a device ONLINE forever.
    private static final long STATUS_FRESHNESS_MS = 60_000L;

    private final Context context;
    private final ContentResolver resolver;
    private final android.content.SharedPreferences prefs;
    private final ScheduledExecutorService worker = Executors.newScheduledThreadPool(2);
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final Object lock = new Object();
    private volatile JSONObject snapshot;
    private volatile String syncState = "unavailable";
    private volatile long lastSyncAt;
    private volatile long networkChangedAt;
    private ContentObserver observer;
    private ConnectivityManager connectivityManager;
    private ConnectivityManager.NetworkCallback networkCallback;

    private static final class AgentProbe {
        final int status;
        final String address;
        AgentProbe(int status, String address) {
            this.status = status;
            this.address = address == null ? "" : address.trim();
        }
    }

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
        networkChangedAt = System.currentTimeMillis();
        synchronized (this) { invalidateMeasurementsForNetworkChange(); }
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
        registerActiveNetworkObserver();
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
        if (connectivityManager != null && networkCallback != null) {
            try { connectivityManager.unregisterNetworkCallback(networkCallback); }
            catch (RuntimeException ignored) {}
            networkCallback = null;
        }
        worker.shutdownNow();
    }

    /** Re-read the already-confirmed RE:Vision device IP as soon as Android changes networks. */
    private void registerActiveNetworkObserver() {
        try {
            connectivityManager = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (connectivityManager == null) return;
            networkCallback = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network network) {
                    refreshAfterNetworkChange("available");
                }
                @Override public void onLost(Network network) {
                    refreshAfterNetworkChange("lost");
                }
                @Override public void onLinkPropertiesChanged(Network network, LinkProperties properties) {
                    refreshAfterNetworkChange("link_properties_changed");
                }
            };
            connectivityManager.registerDefaultNetworkCallback(networkCallback);
        } catch (RuntimeException error) {
            networkCallback = null;
            Log.w(TAG, "Cannot register active network observer", error);
        }
    }

    private void refreshAfterNetworkChange(String reason) {
        if (!started.get()) return;
        worker.execute(() -> {
            if (!started.get()) return;
            synchronized (WidgetDeviceMonitor.this) {
                networkChangedAt = System.currentTimeMillis();
                invalidateMeasurementsForNetworkChange();
                BridgeDiag.log("DEVICE_MIRROR_NETWORK_CHANGE", "event=" + reason);
                refreshFromJanus();
            }
        });
    }

    /** Expire every previous-network presence result immediately, preserving older history. */
    private void invalidateMeasurementsForNetworkChange() {
        JSONObject current = snapshot;
        JSONArray devices = current == null ? null : current.optJSONArray("devices");
        if (devices == null) return;
        for (int i = 0; i < devices.length(); i++) {
            JSONObject device = devices.optJSONObject(i);
            if (device == null) continue;
            appendMeasurement(device.optInt("id", -1), "network_changed", null, -1, -1, "");
        }
    }

    // Network callbacks, ContentObserver notifications and the periodic refresh can
    // arrive together. Serialize Provider reads so a slower failed read cannot race
    // a successful snapshot and overwrite its state.
    private synchronized void refreshFromJanus() {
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

    private synchronized void pingCurrentDevices() {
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
            Log.w(TAG, "Cannot inspect active network; devices remain offline", error);
        }
        for (int i = 0; i < devices.length() && started.get(); i++) {
            JSONObject device = devices.optJSONObject(i);
            if (device == null) continue;
            int id = device.optInt("id", -1);
            if (activeNetwork == null || activeLinks == null) {
                appendMeasurement(id, "offline", null, -1, -1, "");
                continue;
            }
            java.util.List<String> candidates =
                    addressesOnActiveNetwork(profileAddresses(device), activeLinks);
            if (id < 0 || candidates.isEmpty()) {
                // Never probe saved endpoints belonging to a different Wi-Fi/LAN.
                appendMeasurement(id, "offline", null, 0, 0, "");
                continue;
            }
            probe(device, candidates, activeNetwork, activeLinks);
        }
    }

    private java.util.List<String> profileAddresses(JSONObject device) {
        java.util.LinkedHashSet<String> addresses = new java.util.LinkedHashSet<>();
        if (device.optBoolean("revisionDeviceIpCurrent", false)) {
            addAddress(addresses, device.optString("revisionDeviceIp", ""));
        }
        addAddress(addresses, device.optString("statusIp", ""));
        addAddress(addresses, device.optString("broadcastAddress", ""));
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
                addAddress(addresses, profile.optString("statusIp", ""));
                addAddress(addresses, profile.optString("broadcastAddress", ""));
            }
        }
        addAddress(addresses, device.optString("monitorAddress", ""));
        return new java.util.ArrayList<>(addresses);
    }

    private void addAddress(java.util.Set<String> values, String address) {
        if (address == null) return;
        String value = address.trim();
        if (!value.isEmpty()) values.add(value);
    }

    /** Keep only endpoints inside a directly attached subnet of the active network. */
    private java.util.List<String> addressesOnActiveNetwork(
            java.util.List<String> candidates, LinkProperties properties) {
        java.util.LinkedHashSet<String> result = new java.util.LinkedHashSet<>();
        if (candidates == null || properties == null) return new java.util.ArrayList<>(result);
        for (String candidate : candidates) {
            if (isAddressOnActiveNetwork(candidate, properties)) result.add(candidate);
        }
        return new java.util.ArrayList<>(result);
    }

    static boolean isCurrentAddressForNetwork(boolean providerCurrent, long measuredAt,
            long networkChangedAt, String address, LinkProperties properties) {
        return providerCurrent && measuredAt > networkChangedAt
                && isAddressOnActiveNetwork(address, properties);
    }

    static boolean isAddressOnActiveNetwork(String address, LinkProperties properties) {
        if (address == null || address.trim().isEmpty() || properties == null) return false;
        try {
            InetAddress target = InetAddress.getByName(address.trim());
            byte[] targetBytes = target.getAddress();
            for (LinkAddress local : properties.getLinkAddresses()) {
                if (local == null || local.getAddress() == null) continue;
                int prefix = local.getPrefixLength();
                byte[] localBytes = local.getAddress().getAddress();
                if (prefix <= 0 || localBytes.length != targetBytes.length
                        || prefix > localBytes.length * 8) continue;
                int fullBytes = prefix / 8;
                int remainingBits = prefix % 8;
                boolean matches = true;
                for (int i = 0; i < fullBytes; i++) {
                    if (localBytes[i] != targetBytes[i]) { matches = false; break; }
                }
                if (matches && remainingBits > 0) {
                    int mask = (0xff << (8 - remainingBits)) & 0xff;
                    matches = ((localBytes[fullBytes] & 0xff) & mask)
                            == ((targetBytes[fullBytes] & 0xff) & mask);
                }
                if (matches) return true;
            }
        } catch (Exception ignored) { }
        return false;
    }

    private void probe(JSONObject device, java.util.List<String> candidates,
            Network activeNetwork, LinkProperties activeLinks) {
        int deviceId = device.optInt("id", -1);
        AtomicReference<String> state = new AtomicReference<>("error");
        AtomicReference<Long> latency = new AtomicReference<>(null);
        AgentProbe discoveredAgent = probeAgent(device, candidates);
        AgentProbe agent = discoveredAgent.status == 1
                && isAddressOnActiveNetwork(discoveredAgent.address, activeLinks)
                ? discoveredAgent : new AgentProbe(0, "");
        // A verified live Agent IP takes priority over old saved profiles. The provider
        // returns it only after stable device-ID and HMAC verification by RE:Vision.
        java.util.LinkedHashSet<String> ordered = new java.util.LinkedHashSet<>();
        if (agent.status == 1) addAddress(ordered, agent.address);
        if (candidates != null) ordered.addAll(candidates);
        java.util.List<String> probeCandidates = new java.util.ArrayList<>(ordered);
        int sshState = probeSsh(device, probeCandidates);
        String activeAddress = agent.status == 1 ? agent.address : "";
        for (String address : probeCandidates) {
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
                if (activeNetwork != null) ping.setNetwork(activeNetwork);
                ping.run();
            } catch (Exception error) {
                candidateState.set("error");
            }
            if ("ok".equals(candidateState.get())) {
                state.set("ok");
                latency.set(candidateLatency.get());
                // A ping proves reachability, not Windows Agent identity. Keep the
                // IP marked current only when the paired Agent HMAC was verified.
                break;
            }
            if ("timeout".equals(candidateState.get())) state.set("timeout");
        }
        appendMeasurement(deviceId, state.get(), latency.get(), sshState, agent.status, activeAddress);
    }

    private int probeSsh(JSONObject device, java.util.List<String> candidates) {
        if (device == null) return -1;
        int deviceId = device.optInt("id", -1);
        if (deviceId < 0) return -1;
        try {
            Bundle extras = new Bundle();
            extras.putString("activeAddress",
                    candidates == null || candidates.isEmpty() ? "" : candidates.get(0));
            Bundle response = resolver.call(DEVICES_URI, "probe_ssh",
                    String.valueOf(deviceId), extras);
            if (response == null) return 0;
            return response.getInt("ssh", 0);
        } catch (Exception error) {
            Log.w(TAG, "Authenticated SSH status probe failed for device " + deviceId, error);
            return 0;
        }
    }

    /** Verify pairing through Janus' protected provider; no secret enters Bridge Lab. */
    private AgentProbe probeAgent(JSONObject device, java.util.List<String> candidates) {
        if (device == null || !device.optBoolean("agentConfigured", false))
            return new AgentProbe(-1, "");
        int deviceId = device.optInt("id", -1);
        if (deviceId < 0) return new AgentProbe(-1, "");
        try {
            Bundle extras = new Bundle();
            extras.putString("activeAddress",
                    candidates == null || candidates.isEmpty() ? "" : candidates.get(0));
            Bundle response = resolver.call(DEVICES_URI, "probe_windows_agent",
                    String.valueOf(deviceId), extras);
            if (response == null) return new AgentProbe(0, "");
            int state = response.getInt("agent", 0);
            String address = response.getBoolean("addressVerified", false)
                    ? response.getString("address", "") : "";
            return new AgentProbe(state, address);
        } catch (Exception error) {
            Log.w(TAG, "Windows Agent status probe failed", error);
            return new AgentProbe(0, "");
        }
    }

    static boolean isStatusFresh(long sampleAt, long now) {
        return sampleAt > 0L && now >= sampleAt && now - sampleAt <= STATUS_FRESHNESS_MS;
    }

    private void appendMeasurement(int deviceId, String state, Long latencyMs,
            int sshState, int agentState, String activeAddress) {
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
                sample.put("agent", agentState);
                sample.put("activeAddress", activeAddress == null ? "" : activeAddress.trim());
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
                    int sshState = latest == null ? -1 : latest.optInt("ssh", -1);
                    int agentState = latest == null ? -1 : latest.optInt("agent", -1);
                    long latestAt = latest == null ? 0L : latest.optLong("at", 0L);
                    long now = System.currentTimeMillis();
                    long statusAgeMs = latestAt <= 0L || latestAt > now
                            ? Long.MAX_VALUE : now - latestAt;
                    boolean statusFresh = "connected".equals(syncState)
                            && latest != null && latestAt > networkChangedAt
                            && isStatusFresh(latestAt, now);

                    // Display only the IP mirrored from RE:Vision's Device page.
                    // Ping candidates and Windows Agent identity checks remain separate.
                    String measuredAddress = item.optString("revisionDeviceIp", "").trim();
                    long addressMeasuredAt = item.optLong("revisionDeviceIpMeasuredAt", 0L);
                    boolean ipCurrent = "connected".equals(syncState)
                            && isCurrentAddressForNetwork(
                                    item.optBoolean("revisionDeviceIpCurrent", false),
                                    addressMeasuredAt, networkChangedAt,
                                    measuredAddress, activeLinkProperties());
                    String chosenAddress = ipCurrent ? measuredAddress : "";
                    String ipSource = ipCurrent ? item.optString("revisionDeviceIpSource",
                            "revision_device_status_board") : "unavailable";
                    item.put("revisionDeviceIp", chosenAddress);
                    item.put("revisionDeviceIpCurrent", ipCurrent);
                    item.put("revisionDeviceIpSource", ipSource);
                    item.put("ip", chosenAddress);
                    item.put("ipCurrent", ipCurrent);
                    item.put("addressSource", ipSource);
                    item.put("pingState", pingState);
                    item.put("online", statusFresh && ("ok".equals(pingState)
                            || sshState == 1 || sshState == 2
                            || agentState == 1 || agentState == 2 || agentState == 3));
                    item.put("statusFresh", statusFresh);
                    item.put("statusAgeMs", latest == null ? JSONObject.NULL : statusAgeMs);
                    item.put("pingMs", latest == null ? JSONObject.NULL : latest.opt("latencyMs"));
                    item.put("lastPingAt", latest == null ? JSONObject.NULL : latest.opt("at"));
                    item.put("ssh", sshState);
                    item.put("agent", agentState);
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

    private LinkProperties activeLinkProperties() {
        try {
            ConnectivityManager manager = (ConnectivityManager)
                    context.getSystemService(Context.CONNECTIVITY_SERVICE);
            Network network = manager == null ? null : manager.getActiveNetwork();
            return network == null || manager == null ? null : manager.getLinkProperties(network);
        } catch (RuntimeException error) {
            return null;
        }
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

package com.ymid.wakeonlan;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.Observer;

import com.ymid.wakeonlan.persistence.DatabaseInstanceManager;
import com.ymid.wakeonlan.persistence.entities.DeviceEntity;
import com.ymid.wakeonlan.persistence.models.Device;
import com.ymid.wakeonlan.persistence.models.DeviceStatus;
import com.ymid.wakeonlan.ui.list.status.DeviceStatusBoard;
import com.ymid.wakeonlan.ui.list.status.DeviceStatusListener;
import com.ymid.wakeonlan.ui.list.status.DeviceStatusSnapshot;
import com.ymid.wakeonlan.ui.list.status.pool.PingStatusTesterPool;
import com.ymid.wakeonlan.ui.list.status.pool.StatusTestType;
import com.ymid.wakeonlan.ui.list.status.pool.StatusTesterPool;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.Map;
import java.util.HashMap;
import java.util.Set;
import java.util.HashSet;
import java.util.Locale;
import java.net.URL;

/**
 * Read-only, signature-protected projection of the Janus device registry.
 * SQLCipher and its Keystore-managed passphrase remain private to the Janus process.
 * Only display and ping-target metadata is exposed; credentials and SSH secrets are never serialized.
 */
public final class DeviceMirrorProvider extends ContentProvider {
    public static final String AUTHORITY = "com.ymid.wakeonlan.devicemirror";
    public static final String PERMISSION = "com.ymid.wakeonlan.permission.READ_DEVICE_MIRROR";
    public static final Uri DEVICES_URI = Uri.parse("content://" + AUTHORITY + "/devices");
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile boolean observerStarted;
    private LiveData<List<DeviceEntity>> deviceLiveData;
    private Observer<List<DeviceEntity>> deviceObserver;
    private LiveData<Long> statusBoardLiveData;
    private Observer<Long> statusBoardObserver;
    private static final long ACTIVE_ADDRESS_FRESHNESS_MS = 15_000L;
    private final Object mirrorProbeLock = new Object();
    private final Map<Integer, String> mirrorProbeFingerprints = new HashMap<>();
    private final Map<Integer, Device> mirrorProbeDevices = new HashMap<>();

    @Override
    public boolean onCreate() {
        return getContext() != null;
    }

    @Override
    public Bundle call(@NonNull String method, @Nullable String arg, @Nullable Bundle extras) {
        Context context = getContext();
        if (context == null) return error("provider_unavailable");
        context.enforceCallingPermission(PERMISSION, "Janus device mirror permission required");
        if ("probe_ssh".equals(method)) {
            int deviceId;
            try { deviceId = Integer.parseInt(arg == null ? "" : arg.trim()); }
            catch (NumberFormatException invalid) { return error("invalid_device_id"); }
            if (deviceId < 0) return error("invalid_device_id");
            try {
                DeviceEntity row = DatabaseInstanceManager.getInstance(context)
                        .deviceDao().getById(deviceId);
                if (row == null) return error("device_not_found");
                com.ymid.wakeonlan.persistence.models.Device device =
                        new com.ymid.wakeonlan.persistence.mapper.DeviceEntityMapper().entityToModel(row);
                String activeAddress = extras == null ? "" : extras.getString("activeAddress", "");
                Bundle result = new Bundle();
                result.putInt("ssh", com.ymid.wakeonlan.voice.DeviceConnectionStatusProbe
                        .probeSsh(context, device, activeAddress));
                return result;
            } catch (Exception failure) {
                return error("ssh_probe_failed");
            }
        }
        if ("probe_windows_agent".equals(method)) {
            int deviceId;
            try { deviceId = Integer.parseInt(arg == null ? "" : arg.trim()); }
            catch (NumberFormatException invalid) { return error("invalid_device_id"); }
            if (deviceId < 0) return error("invalid_device_id");
            try {
                DeviceEntity row = DatabaseInstanceManager.getInstance(context)
                        .deviceDao().getById(deviceId);
                if (row == null) return error("device_not_found");
                com.ymid.wakeonlan.persistence.models.Device device =
                        new com.ymid.wakeonlan.persistence.mapper.DeviceEntityMapper().entityToModel(row);
                String activeAddress = extras == null ? "" : extras.getString("activeAddress", "");
                // Use the same live route resolver as the RE:Vision device card.
                // It discovers the paired Agent by stable ID, verifies the HMAC secret,
                // and only then returns its current IP address.
                JSONObject live = com.ymid.wakeonlan.voice.WindowsAgentClient
                        .liveStatusForDevice(context, device);
                Bundle result = new Bundle();
                int state = live.optInt("status", 0);
                result.putInt("agent", state);
                result.putString("address", state == 1 ? live.optString("address", "") : "");
                result.putBoolean("addressVerified", state == 1
                        && !live.optString("address", "").trim().isEmpty());
                result.putString("agentError", live.optString("error", ""));
                return result;
            } catch (Exception failure) {
                return error("agent_probe_failed");
            }
        }
        if (!"read_devices_snapshot".equals(method)) return error("unsupported_method");

        // Observe Room invalidations in Janus. Bridge Lab receives a ContentObserver
        // notification and requests a fresh, read-only snapshot.
        ensureObserverOnMain();
        try {
            List<DeviceEntity> rows = DatabaseInstanceManager.getInstance(context)
                    .deviceDao().getAll();
            // The visible device order is stored by DeviceListFragment in SharedPreferences,
            // not in the Room table. Apply that exact order to every external mirror snapshot.
            String savedOrder = context.getSharedPreferences("revision_device_order", Context.MODE_PRIVATE)
                    .getString("device_ids", "");
            if (savedOrder != null && !savedOrder.trim().isEmpty()) {
                java.util.Map<Integer, Integer> rank = new java.util.HashMap<>();
                String[] ids = savedOrder.split(",");
                for (int i = 0; i < ids.length; i++) {
                    try { rank.put(Integer.parseInt(ids[i].trim()), i); }
                    catch (NumberFormatException ignored) { }
                }
                java.util.Collections.sort(rows, java.util.Comparator.comparingInt(
                        row -> rank.getOrDefault(row.id, Integer.MAX_VALUE)));
            }
            List<com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity> pairedAgents =
                    new com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry(context).getAll();
            JSONArray devices = new JSONArray();
            Set<Integer> activeDeviceIds = new HashSet<>();
            for (DeviceEntity row : rows) {
                if (row == null) continue;
                activeDeviceIds.add(row.id);
                Device deviceModel = new com.ymid.wakeonlan.persistence.mapper.DeviceEntityMapper()
                        .entityToModel(row);
                ensureMirrorStatusProbe(context, deviceModel);
                JSONObject item = new JSONObject();
                item.put("id", row.id);
                item.put("name", safe(row.name));
                item.put("groupName", safe(row.groupName));
                // Exact IP displayed above this device name on the RE:Vision Device page.
                // Read the same in-memory DeviceStatusBoard used by DeviceItemViewHolder;
                // never substitute a configured profile or saved endpoint for display.
                com.ymid.wakeonlan.ui.list.status.DeviceStatusBoard statusBoard =
                        com.ymid.wakeonlan.ui.list.status.DeviceStatusBoard.getInstance();
                String revisionDeviceIp = safe(statusBoard.getLastActiveAddress(row.id));
                com.ymid.wakeonlan.persistence.models.DeviceStatus revisionDeviceStatus =
                        statusBoard.getStatus(row.id);
                long revisionDeviceIpMeasuredAt = statusBoard.getLastActiveAddressMeasuredAt(row.id);
                long revisionDeviceIpAgeMs = revisionDeviceIpMeasuredAt > 0L
                        ? System.currentTimeMillis() - revisionDeviceIpMeasuredAt : Long.MAX_VALUE;
                boolean revisionDeviceIpFresh = revisionDeviceIpAgeMs >= 0L
                        && revisionDeviceIpAgeMs <= ACTIVE_ADDRESS_FRESHNESS_MS;
                boolean revisionDeviceIpCurrent = !revisionDeviceIp.isEmpty()
                        && revisionDeviceStatus == DeviceStatus.ONLINE
                        && revisionDeviceIpFresh;
                item.put("revisionDeviceIp", revisionDeviceIp);
                item.put("revisionDeviceIpCurrent", revisionDeviceIpCurrent);
                item.put("revisionDeviceIpFresh", revisionDeviceIpFresh);
                item.put("revisionDeviceIpMeasuredAt", revisionDeviceIpMeasuredAt);
                item.put("revisionDeviceIpAgeMs", revisionDeviceIpAgeMs == Long.MAX_VALUE
                        ? JSONObject.NULL : revisionDeviceIpAgeMs);
                item.put("revisionDeviceIpSource", revisionDeviceIp.isEmpty()
                        ? "unavailable" : "revision_device_status_board");
                // Backward-compatible aliases now mirror the Device-page value exactly.
                item.put("ip", revisionDeviceIp);
                item.put("ipCurrent", revisionDeviceIpCurrent);
                item.put("addressSource", revisionDeviceIp.isEmpty()
                        ? "unavailable" : "revision_device_status_board");
                // Mirror all non-secret network targets. The active Wi-Fi profile is
                // selected by Bridge Lab from Android's current LinkProperties/routes.
                String address = firstNonBlank(row.statusIp,
                        firstNonBlank(row.broadcastAddress, row.sshAddress));
                // Saved endpoints remain available only as ping candidates.
                item.put("monitorAddress", address);
                item.put("statusIp", safe(row.statusIp));
                item.put("broadcastAddress", safe(row.broadcastAddress));
                item.put("networkProfilesJson", safe(row.networkProfilesJson));
                item.put("sshAddress", safe(row.sshAddress));
                item.put("sshPort", row.sshPort == null ? 22 : row.sshPort.intValue());
                item.put("sshConfigured", !safe(row.sshAddress).isEmpty());
                com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity pairedAgent =
                        findPairedAgent(row, pairedAgents);
                item.put("agentConfigured", pairedAgent != null);
                item.put("agentDeviceId", pairedAgent == null ? "" : safe(pairedAgent.deviceId));
                devices.put(item);
            }
            pruneMirrorStatusProbes(context, activeDeviceIds);
            JSONObject snapshot = new JSONObject();
            snapshot.put("schemaVersion", 1);
            snapshot.put("source", "Janus");
            snapshot.put("generatedAt", System.currentTimeMillis());
            snapshot.put("devices", devices);
            Bundle result = new Bundle();
            result.putString("json", snapshot.toString());
            return result;
        } catch (Exception error) {
            return error("database_read_failed");
        }
    }


    /** Associate a Janus device with exactly one enabled pairing; never mirror its secret. */
    private static com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity findPairedAgent(
            DeviceEntity device,
            List<com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity> agents) {
        if (device == null || agents == null) return null;
        String wantedName = normalizeName(device.name);
        Set<String> deviceHosts = new HashSet<>();
        addHost(deviceHosts, device.statusIp);
        addHost(deviceHosts, device.sshAddress);
        addHost(deviceHosts, device.broadcastAddress);
        try {
            JSONArray profiles = new JSONArray(safe(device.networkProfilesJson));
            for (int i = 0; i < profiles.length(); i++) {
                JSONObject profile = profiles.optJSONObject(i);
                if (profile == null) continue;
                addHost(deviceHosts, profile.optString("statusIp", ""));
                addHost(deviceHosts, profile.optString("broadcastAddress", ""));
            }
        } catch (Exception ignored) { }
        com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity match = null;
        int matches = 0;
        for (com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity agent : agents) {
            if (agent == null || !agent.enabled) continue;
            boolean same = !wantedName.isEmpty() && wantedName.equals(normalizeName(agent.displayName));
            try {
                JSONArray aliases = new JSONArray(safe(agent.voiceAliasesJson));
                for (int i = 0; !same && i < aliases.length(); i++)
                    same = wantedName.equals(normalizeName(aliases.optString(i, "")));
            } catch (Exception ignored) { }
            if (!same && !deviceHosts.isEmpty()) {
                Set<String> agentHosts = new HashSet<>();
                addHost(agentHosts, agent.baseUrl);
                try {
                    JSONArray endpoints = new JSONArray(safe(agent.endpointUrlsJson));
                    for (int i = 0; i < endpoints.length(); i++)
                        addHost(agentHosts, endpoints.optString(i, ""));
                } catch (Exception ignored) { }
                for (String host : deviceHosts) if (agentHosts.contains(host)) { same = true; break; }
            }
            if (same) { match = agent; matches++; }
        }
        return matches == 1 ? match : null;
    }

    private static String normalizeName(String value) {
        return safe(value).toLowerCase(Locale.ROOT).replaceAll("[\\s\\p{Punct}]+", "");
    }

    private static void addHost(Set<String> hosts, String endpoint) {
        String value = safe(endpoint);
        if (value.isEmpty()) return;
        try {
            if (!value.contains("://")) value = "http://" + value;
            String host = new URL(value).getHost();
            if (!host.isEmpty()) hosts.add(host.toLowerCase(Locale.ROOT));
        } catch (Exception ignored) { }
    }

    /**
     * Keep the exact same route-aware RE:Vision ping probe running while the app's
     * device screen is not visible. Its result is written to DeviceStatusBoard,
     * which remains the single source of the IP shown on the Device page.
     */
    private void ensureMirrorStatusProbe(Context context, Device device) {
        if (context == null || device == null) return;
        final int deviceId = device.id;
        String fingerprint = safe(device.name) + "|" + safe(device.statusIp) + "|"
                + safe(device.broadcastAddress) + "|" + safe(device.sshAddress) + "|"
                + safe(device.networkProfilesJson) + "|" + safe(device.macAddress);
        synchronized (mirrorProbeLock) {
            if (fingerprint.equals(mirrorProbeFingerprints.get(deviceId))) return;
            mirrorProbeFingerprints.put(deviceId, fingerprint);
            mirrorProbeDevices.put(deviceId, device);
        }

        try {
            StatusTesterPool pool = PingStatusTesterPool.getInstance(context.getApplicationContext());
            pool.schedule(device, new DeviceStatusListener() {
                private void record(DeviceStatusSnapshot snapshot) {
                    if (snapshot == null) return;
                    mainHandler.post(() ->
                            DeviceStatusBoard.getInstance().record(deviceId, snapshot));
                }

                @Override public void onStatusAvailable(DeviceStatus status) {
                    record(new DeviceStatusSnapshot(status, null));
                }

                @Override public void onStatusSnapshotAvailable(DeviceStatusSnapshot snapshot) {
                    record(snapshot);
                }
            }, StatusTestType.MIRROR);
        } catch (RuntimeException error) {
            synchronized (mirrorProbeLock) {
                if (fingerprint.equals(mirrorProbeFingerprints.get(deviceId))) {
                    mirrorProbeFingerprints.remove(deviceId);
                    mirrorProbeDevices.remove(deviceId);
                }
            }
        }
    }

    private void pruneMirrorStatusProbes(Context context, Set<Integer> activeDeviceIds) {
        Map<Integer, Device> removed = new HashMap<>();
        synchronized (mirrorProbeLock) {
            for (Map.Entry<Integer, Device> entry : new HashMap<>(mirrorProbeDevices).entrySet()) {
                if (!activeDeviceIds.contains(entry.getKey())) {
                    removed.put(entry.getKey(), entry.getValue());
                    mirrorProbeDevices.remove(entry.getKey());
                    mirrorProbeFingerprints.remove(entry.getKey());
                }
            }
        }
        if (removed.isEmpty()) return;
        StatusTesterPool pool = PingStatusTesterPool.getInstance(context.getApplicationContext());
        for (Device device : removed.values()) {
            pool.stopSingle(device, StatusTestType.MIRROR);
        }
    }

    private void ensureObserverOnMain() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post(this::ensureObserverOnMain);
            return;
        }
        if (observerStarted || getContext() == null) return;
        observerStarted = true;
        try {
            deviceLiveData = DatabaseInstanceManager.getInstance(getContext())
                    .deviceDao().getAllAsObservable();
            deviceObserver = new Observer<List<DeviceEntity>>() {
                @Override public void onChanged(List<DeviceEntity> ignored) {
                    Context context = getContext();
                    if (context != null) context.getContentResolver().notifyChange(DEVICES_URI, null);
                }
            };
            deviceLiveData.observeForever(deviceObserver);
            statusBoardLiveData = com.ymid.wakeonlan.ui.list.status.DeviceStatusBoard
                    .getInstance().getChanges();
            statusBoardObserver = new Observer<Long>() {
                @Override public void onChanged(Long ignored) {
                    Context context = getContext();
                    if (context != null) context.getContentResolver().notifyChange(DEVICES_URI, null);
                }
            };
            statusBoardLiveData.observeForever(statusBoardObserver);
        } catch (RuntimeException error) {
            observerStarted = false;
        }
    }

    private static Bundle error(String code) {
        Bundle result = new Bundle();
        result.putString("error", code);
        return result;
    }

    private static String safe(String value) {
        return value == null ? "" : value.trim();
    }

    private static String firstNonBlank(String first, String second) {
        String a = safe(first);
        return a.isEmpty() ? safe(second) : a;
    }

    @Nullable @Override public Cursor query(@NonNull Uri uri, @Nullable String[] projection,
            @Nullable String selection, @Nullable String[] selectionArgs, @Nullable String sortOrder) {
        throw new UnsupportedOperationException("Use read_devices_snapshot");
    }

    @Nullable @Override public String getType(@NonNull Uri uri) { return null; }

    @Nullable @Override public Uri insert(@NonNull Uri uri, @Nullable ContentValues values) {
        throw new UnsupportedOperationException("Read only");
    }

    @Override public int delete(@NonNull Uri uri, @Nullable String selection, @Nullable String[] selectionArgs) {
        throw new UnsupportedOperationException("Read only");
    }

    @Override public int update(@NonNull Uri uri, @Nullable ContentValues values,
            @Nullable String selection, @Nullable String[] selectionArgs) {
        throw new UnsupportedOperationException("Read only");
    }
}

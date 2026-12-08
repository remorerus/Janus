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

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;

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

    @Override
    public boolean onCreate() {
        return getContext() != null;
    }

    @Override
    public Bundle call(@NonNull String method, @Nullable String arg, @Nullable Bundle extras) {
        Context context = getContext();
        if (context == null) return error("provider_unavailable");
        context.enforceCallingPermission(PERMISSION, "Janus device mirror permission required");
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
            JSONArray devices = new JSONArray();
            for (DeviceEntity row : rows) {
                if (row == null) continue;
                JSONObject item = new JSONObject();
                item.put("id", row.id);
                item.put("name", safe(row.name));
                item.put("groupName", safe(row.groupName));
                // Mirror all non-secret network targets. The active Wi-Fi profile is
                // selected by Bridge Lab from Android's current LinkProperties/routes.
                String address = firstNonBlank(row.statusIp,
                        firstNonBlank(row.broadcastAddress, row.sshAddress));
                item.put("monitorAddress", address); // legacy fallback
                item.put("ip", address);
                item.put("ipCurrent", !safe(row.statusIp).isEmpty());
                item.put("addressSource", !safe(row.statusIp).isEmpty() ? "statusIp"
                        : (!safe(row.broadcastAddress).isEmpty() ? "broadcastAddress"
                        : (!safe(row.sshAddress).isEmpty() ? "sshAddress" : "none")));
                item.put("statusIp", safe(row.statusIp));
                item.put("broadcastAddress", safe(row.broadcastAddress));
                item.put("networkProfilesJson", safe(row.networkProfilesJson));
                item.put("sshAddress", safe(row.sshAddress));
                item.put("sshPort", row.sshPort == null ? 22 : row.sshPort.intValue());
                item.put("sshConfigured", !safe(row.sshAddress).isEmpty());
                devices.put(item);
            }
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

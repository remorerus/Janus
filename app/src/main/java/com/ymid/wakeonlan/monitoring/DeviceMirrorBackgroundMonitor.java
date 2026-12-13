package com.ymid.wakeonlan.monitoring;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkRequest;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.lifecycle.LiveData;
import androidx.lifecycle.Observer;

import com.ymid.wakeonlan.persistence.models.Device;
import com.ymid.wakeonlan.persistence.models.DeviceStatus;
import com.ymid.wakeonlan.persistence.repository.DeviceRepository;
import com.ymid.wakeonlan.ui.list.status.DeviceStatusBoard;
import com.ymid.wakeonlan.ui.list.status.DeviceStatusListener;
import com.ymid.wakeonlan.ui.list.status.DeviceStatusSnapshot;
import com.ymid.wakeonlan.ui.list.status.pool.PingStatusTesterPool;
import com.ymid.wakeonlan.ui.list.status.pool.StatusTestType;
import com.ymid.wakeonlan.ui.list.status.pool.StatusTesterPool;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Keeps the DeviceStatusBoard feed alive for Device Mirror widgets without
 * depending on Voice Bridge Accessibility or a visible RE:Vision Activity.
 *
 * Janus is started by Bridge Lab's signature-protected ContentProvider request.
 * Once SQLCipher is ready, this observer subscribes to the existing shared ping
 * pool and records the route-aware snapshots used by the Device screen.
 */
public final class DeviceMirrorBackgroundMonitor {
    private static final String TAG = "RevisionDeviceMirror";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ScheduledExecutorService STARTER =
            Executors.newSingleThreadScheduledExecutor();
    private static final AtomicBoolean START_REQUESTED = new AtomicBoolean(false);
    private static final AtomicBoolean NETWORK_CALLBACK_REGISTERED = new AtomicBoolean(false);
    private static final Object NETWORK_REFRESH_LOCK = new Object();
    private static volatile LiveData<List<Device>> devicesLiveData;
    private static volatile List<Device> latestDevices = Collections.emptyList();
    private static ScheduledFuture<?> pendingNetworkRefresh;

    private DeviceMirrorBackgroundMonitor() { }

    public static void start(Context context) {
        if (context == null || !START_REQUESTED.compareAndSet(false, true)) return;
        Context appContext = context.getApplicationContext();
        STARTER.execute(() -> {
            registerNetworkCallback(appContext);
            attach(appContext);
        });
    }

    private static void registerNetworkCallback(Context context) {
        if (!NETWORK_CALLBACK_REGISTERED.compareAndSet(false, true)) return;
        ConnectivityManager manager = (ConnectivityManager)
                context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (manager == null) {
            NETWORK_CALLBACK_REGISTERED.set(false);
            Log.w(TAG, "ConnectivityManager unavailable; background IP checks remain active");
            return;
        }

        ConnectivityManager.NetworkCallback callback = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network network) {
                requestNetworkRefresh(context, "active_network_available");
            }

            @Override public void onLost(Network network) {
                requestNetworkRefresh(context, "active_network_lost");
            }

            @Override public void onLinkPropertiesChanged(Network network,
                    android.net.LinkProperties linkProperties) {
                requestNetworkRefresh(context, "active_network_routes_changed");
            }
        };

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                manager.registerDefaultNetworkCallback(callback);
            } else {
                manager.registerNetworkCallback(new NetworkRequest.Builder().build(), callback);
            }
            Log.i(TAG, "Network callback registered for active-network changes");
        } catch (RuntimeException failure) {
            NETWORK_CALLBACK_REGISTERED.set(false);
            Log.e(TAG, "Could not register active-network callback", failure);
        }
    }

    /**
     * Wi-Fi handovers can emit onAvailable and multiple route callbacks in quick
     * succession. Collapse them into one refresh and reuse the exact same
     * StatusTestType.MIRROR / PingRunnable path as the Device screen.
     */
    private static void requestNetworkRefresh(Context context, String reason) {
        synchronized (NETWORK_REFRESH_LOCK) {
            if (pendingNetworkRefresh != null) pendingNetworkRefresh.cancel(false);
            pendingNetworkRefresh = STARTER.schedule(() -> {
                List<Device> snapshot = latestDevices;
                if (snapshot.isEmpty()) {
                    Log.d(TAG, "Network changed (" + reason + "); no mirrored devices yet");
                    return;
                }
                Log.i(TAG, "Network changed (" + reason + "); refreshing "
                        + snapshot.size() + " device status check(s)");
                MAIN.post(() -> syncDevices(context, snapshot));
            }, 700L, TimeUnit.MILLISECONDS);
        }
    }

    private static void attach(Context context) {
        if (devicesLiveData != null) return;
        try {
            LiveData<List<Device>> source =
                    DeviceRepository.getInstance(context).getAllAsObservable();
            Observer<List<Device>> observer = devices -> syncDevices(context, devices);
            MAIN.post(() -> {
                if (devicesLiveData != null) return;
                try {
                    devicesLiveData = source;
                    source.observeForever(observer);
                    Log.i(TAG, "Background Device Mirror monitor attached without opening Activity");
                } catch (RuntimeException failure) {
                    devicesLiveData = null;
                    Log.e(TAG, "Unable to attach background device observer; retrying", failure);
                    retryAttach(context);
                }
            });
        } catch (RuntimeException failure) {
            Log.e(TAG, "Database not ready for background device monitor; retrying", failure);
            retryAttach(context);
        }
    }

    private static void retryAttach(Context context) {
        STARTER.schedule(() -> attach(context), 5L, TimeUnit.SECONDS);
    }

    private static void retrySync(Context context, List<Device> devices) {
        STARTER.schedule(() -> MAIN.post(() -> syncDevices(context, devices)),
                5L, TimeUnit.SECONDS);
    }

    private static void syncDevices(Context context, List<Device> devices) {
        try {
            latestDevices = devices == null
                    ? Collections.emptyList() : new ArrayList<>(devices);
            StatusTesterPool pool =
                    PingStatusTesterPool.getInstance(context.getApplicationContext());
            // Replace only this monitor's subscribers after device edits. Other
            // Device-screen consumers retain their listeners in the shared pool.
            pool.stopAllForType(StatusTestType.MIRROR);
            if (devices == null) return;

            int scheduled = 0;
            for (Device device : devices) {
                if (device == null) continue;
                final int deviceId = device.id;
                pool.schedule(device, new DeviceStatusListener() {
                    private void record(DeviceStatusSnapshot snapshot) {
                        if (snapshot == null) return;
                        // DeviceStatusBoard accepts a new active address only from a
                        // successful ONLINE snapshot with a non-empty measured address.
                        // OFFLINE/UNKNOWN snapshots therefore retain the last known IP.
                        MAIN.post(() -> DeviceStatusBoard.getInstance().record(deviceId, snapshot));
                    }

                    @Override public void onStatusAvailable(DeviceStatus status) {
                        record(new DeviceStatusSnapshot(status, null));
                    }

                    @Override public void onStatusSnapshotAvailable(DeviceStatusSnapshot snapshot) {
                        record(snapshot);
                    }
                }, StatusTestType.MIRROR);
                scheduled++;
            }
            Log.i(TAG, "Background Device Mirror monitoring " + scheduled + " saved device(s)");
        } catch (RuntimeException failure) {
            Log.e(TAG, "Could not schedule background Device Mirror probes; retrying", failure);
            retrySync(context, devices);
        }
    }
}

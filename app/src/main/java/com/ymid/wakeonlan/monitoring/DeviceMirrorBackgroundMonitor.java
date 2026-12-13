package com.ymid.wakeonlan.monitoring;

import android.content.Context;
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

import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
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
    private static volatile LiveData<List<Device>> devicesLiveData;

    private DeviceMirrorBackgroundMonitor() { }

    public static void start(Context context) {
        if (context == null || !START_REQUESTED.compareAndSet(false, true)) return;
        Context appContext = context.getApplicationContext();
        STARTER.execute(() -> attach(appContext));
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

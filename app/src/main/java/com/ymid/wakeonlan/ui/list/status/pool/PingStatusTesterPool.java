package com.ymid.wakeonlan.ui.list.status.pool;

import android.content.Context;

import android.util.Log;

import androidx.annotation.NonNull;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import com.ymid.wakeonlan.persistence.models.Device;
import com.ymid.wakeonlan.ui.list.status.DeviceStatusListener;
import com.ymid.wakeonlan.ui.list.status.DeviceStatusTesterBuilder;
import com.ymid.wakeonlan.ui.list.status.PingDeviceStatusTesterBuilder;

public class PingStatusTesterPool implements StatusTesterPool {

    private static ScheduledExecutorService EXECUTOR = newExecutor();
    private static ScheduledExecutorService newExecutor() {
        return Executors.newScheduledThreadPool(15);
    }

    /**
     * The :device_mirror process owns only MIRROR probes. After its last probe
     * is cancelled, release its otherwise-idle 15-thread scheduler completely.
     * The main Janus process has a separate classloader/process and is untouched.
     */
    public static synchronized void shutdownIfIdle() {
        synchronized (STATUS_LOCK) {
            if (!statusCheckMap.isEmpty()) return;
            EXECUTOR.shutdownNow();
            EXECUTOR = newExecutor();
        }
    }

    private static final int STATUS_CHECK_DELAY_SECONDS = 1;

    private static final Object STATUS_LOCK = new Object();

    private static Map<Integer, StatusTestItem> statusCheckMap = new HashMap<>(15);

    private static PingStatusTesterPool INSTANCE;
    private final PingDeviceStatusTesterBuilder deviceStatusTester;

    private PingStatusTesterPool(Context context) {
        deviceStatusTester = new PingDeviceStatusTesterBuilder(context);
    }

    public static synchronized StatusTesterPool getInstance(Context context) {
        if (INSTANCE == null) {
            INSTANCE = new PingStatusTesterPool(context);
        } else {
            INSTANCE.deviceStatusTester.setContext(context);
        }
        return INSTANCE;
    }

    /** Backward-compatible access for non-UI callers that do not need route-aware pings. */
    public static synchronized StatusTesterPool getInstance() {
        if (INSTANCE == null) INSTANCE = new PingStatusTesterPool(null);
        return INSTANCE;
    }

    @Override
    public void schedule(Device device, DeviceStatusListener deviceStatusListener, StatusTestType statusTestType) {
        synchronized (STATUS_LOCK) {
            StatusTestItem statusTestItem;

            if (statusCheckMap.containsKey(device.id) && statusCheckMap.get(device.id) != null) {
                Log.w(getClass().getSimpleName(), "Another status check already running for device " + device.name);

                statusTestItem = statusCheckMap.get(device.id);

                if (statusTestItem == null) {
                    throw new IllegalStateException("Item can not be null at this point");
                }

                statusTestItem.addOrReplaceStatusListener(statusTestType, deviceStatusListener);
            } else {
                statusTestItem = new StatusTestItem(device);
                statusTestItem.addOrReplaceStatusListener(statusTestType, deviceStatusListener);
            }

            ScheduledFuture<?> scheduledFuture =
                    EXECUTOR.scheduleWithFixedDelay(deviceStatusTester.buildStatusTestCallable(device, statusTestItem),
                            0, STATUS_CHECK_DELAY_SECONDS, TimeUnit.SECONDS);
            statusTestItem.setOrUpdateRunnable(scheduledFuture);

            statusCheckMap.put(device.id, statusTestItem);
            Log.d(getClass().getSimpleName(), "Successfully scheduled new status check for device " + device.name + " of type " + statusTestType);
            Log.d(getClass().getSimpleName(), "Total of " + statusCheckMap.size() + " status checks currently running");
        }
    }

    @Override
    public void stopSingle(@NonNull Device device, StatusTestType testType) {
        Log.d(getClass().getSimpleName(), "Stopping status checks for device " + device.name + " of type " + testType);

        synchronized (STATUS_LOCK) {
            StatusTestItem statusTestItem = statusCheckMap.get(device.id);

            if (statusTestItem == null) {
                return;
            }

            if (statusTestItem.removeListenerAndCancelIfApplicable(testType)) {
                statusCheckMap.remove(device.id);
            }
        }
    }

    @Override
    public void stopAllForType(StatusTestType testType) {
        Log.d(getClass().getSimpleName(), "Stopping all status checks of type " + testType);

        Map<Integer, StatusTestItem> updatedList = new HashMap<>(8);

        synchronized (STATUS_LOCK) {
            statusCheckMap.values().forEach(statusTestItem -> {
                if (!statusTestItem.removeListenerAndCancelIfApplicable(testType)) {
                    updatedList.put(statusTestItem.getDevice().id, statusTestItem);
                }
            });

            statusCheckMap = updatedList;
        }
    }

    @Override
    public void pauseAllForType(StatusTestType testType) {
        Log.i(getClass().getSimpleName(), "Pausing all pings of type " + testType);

        synchronized (STATUS_LOCK) {
            statusCheckMap.values().forEach(item -> item.pausePingRunnable(testType));
        }
    }

    @Override
    public void resumeAll() {
        Log.i(getClass().getSimpleName(), "Resuming all previously scheduled pings");

        synchronized (STATUS_LOCK) {
            statusCheckMap.values().forEach(item -> {
                Device device = item.getDevice();

                ScheduledFuture<?> scheduledFuture =
                        EXECUTOR.scheduleWithFixedDelay(deviceStatusTester.buildStatusTestCallable(device, item),
                                0, STATUS_CHECK_DELAY_SECONDS, TimeUnit.SECONDS);
                item.setOrUpdateRunnable(scheduledFuture);
            });
        }
    }

}

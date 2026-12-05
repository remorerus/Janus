package com.ymid.wakeonlan.ui.list.status;

import android.os.SystemClock;

import androidx.annotation.MainThread;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.ymid.wakeonlan.persistence.models.DeviceStatus;

/**
 * Shared in-memory status cache for the device list and the local AIUI bridge.
 * Ping history is shared by the Android cards and the persistent Rokid widget.
 * SSH and Windows Agent probe snapshots are synchronized because both the UI and bridge refresh them.
 */
public final class DeviceStatusBoard {

    public static final int HISTORY_SIZE = 24;
    private static final long WAKE_WINDOW_MS = 120_000;

    private static final DeviceStatusBoard INSTANCE = new DeviceStatusBoard();

    private final Map<Integer, Deque<Long>> latencyHistory = new HashMap<>();
    // A single ping snapshot can be delivered to both LIST and WIDGET listeners.
    // Keep it once in the shared 24-sample history.
    private final Map<Integer, Long> lastLatencySnapshotAtMs = new HashMap<>();
    private final Map<Integer, DeviceStatus> lastStatus = new HashMap<>();
    private final Map<Integer, Integer> sshStatus = new HashMap<>();
    private final Map<Integer, Integer> agentStatus = new HashMap<>();
    private final Map<Integer, Long> serviceMeasuredAt = new HashMap<>();
    private final Map<Integer, String> lastActiveAddress = new HashMap<>();
    private final Map<Integer, String> previousActiveAddress = new HashMap<>();
    private final Map<Integer, String> lastActiveMacAddress = new HashMap<>();
    private final Map<Integer, Long> wakeSentAt = new HashMap<>();
    private final MutableLiveData<Long> changes = new MutableLiveData<>(0L);

    private DeviceStatusBoard() {
    }

    public static DeviceStatusBoard getInstance() {
        return INSTANCE;
    }

    /** Emits a new value every time a status is recorded. */
    public LiveData<Long> getChanges() {
        return changes;
    }

    @MainThread
    public synchronized boolean record(int deviceId, DeviceStatusSnapshot snapshot) {
        DeviceStatus status = snapshot.getStatus();
        boolean addressChanged = false;
        if (status == DeviceStatus.ONLINE) {
            wakeSentAt.remove(deviceId);
            Long latency = snapshot.getLatencyMs();
            if (latency != null) {
                long measuredAt = snapshot.getMeasuredAtMs();
                Long previousSampleAt = lastLatencySnapshotAtMs.get(deviceId);
                if (previousSampleAt == null || previousSampleAt.longValue() != measuredAt) {
                    Deque<Long> history = latencyHistory.computeIfAbsent(deviceId, id -> new ArrayDeque<>());
                    history.addLast(latency);
                    while (history.size() > HISTORY_SIZE) {
                        history.removeFirst();
                    }
                    lastLatencySnapshotAtMs.put(deviceId, measuredAt);
                }
            }
            String address = snapshot.getActiveAddress();
            if (address != null && !address.trim().isEmpty()) {
                String previousAddress = lastActiveAddress.put(deviceId, address.trim());
                addressChanged = previousAddress != null && !previousAddress.equalsIgnoreCase(address.trim());
                if (addressChanged) {
                    previousActiveAddress.put(deviceId, previousAddress.trim());
                }
                String mac = snapshot.getActiveMacAddress();
                if (mac == null || mac.trim().isEmpty()) {
                    lastActiveMacAddress.remove(deviceId);
                } else {
                    lastActiveMacAddress.put(deviceId, mac.trim());
                }
            }
        } else if (status == DeviceStatus.OFFLINE) {
            // Keep the last 24 successful samples while a device is temporarily offline.
            // The graph is history, not a live-only indicator, so do not clear it here.
            // Keep the last measured timestamp as well to avoid duplicate delivery.
            // The last confirmed address is retained until a newer successful probe arrives.
        }

        DeviceStatus previous = lastStatus.put(deviceId, status);
        if (previous != status || status == DeviceStatus.ONLINE) {
            changes.setValue(SystemClock.elapsedRealtime());
        }
        return addressChanged;
    }

    public synchronized DeviceStatus getStatus(int deviceId) {
        DeviceStatus status = lastStatus.get(deviceId);
        return status == null ? DeviceStatus.UNKNOWN : status;
    }

    /** Shared cache of the exact SSH-key and Windows-Agent probes shown in device cards. */
    public synchronized void recordConnectionServices(int deviceId, int sshResult, int agentResult) {
        sshStatus.put(deviceId, sshResult);
        agentStatus.put(deviceId, agentResult);
        serviceMeasuredAt.put(deviceId, System.currentTimeMillis());
        changes.postValue(SystemClock.elapsedRealtime());
    }

    public synchronized int getSshStatus(int deviceId) {
        Integer value = sshStatus.get(deviceId);
        return value == null ? -2 : value;
    }

    public synchronized int getAgentStatus(int deviceId) {
        Integer value = agentStatus.get(deviceId);
        return value == null ? -2 : value;
    }

    public synchronized long getServiceMeasuredAt(int deviceId) {
        Long value = serviceMeasuredAt.get(deviceId);
        return value == null ? 0L : value;
    }

    public synchronized String getLastActiveAddress(int deviceId) {
        return lastActiveAddress.get(deviceId);
    }

    /** Previous endpoint in the most recent confirmed network transition, if any. */
    public synchronized String getPreviousActiveAddress(int deviceId) {
        return previousActiveAddress.get(deviceId);
    }

    public synchronized String getLastActiveMacAddress(int deviceId) {
        return lastActiveMacAddress.get(deviceId);
    }

    @MainThread
    public void markWakeSent(int deviceId) {
        wakeSentAt.put(deviceId, SystemClock.elapsedRealtime());
        changes.setValue(SystemClock.elapsedRealtime());
    }

    @MainThread
    public boolean isWaking(int deviceId) {
        Long sentAt = wakeSentAt.get(deviceId);
        if (sentAt == null) {
            return false;
        }
        if (SystemClock.elapsedRealtime() - sentAt > WAKE_WINDOW_MS) {
            wakeSentAt.remove(deviceId);
            return false;
        }
        return lastStatus.get(deviceId) != DeviceStatus.ONLINE;
    }

    /** Thread-safe snapshot for the loopback bridge and the Android device cards. */
    public synchronized List<Long> getLatencyHistory(int deviceId) {
        Deque<Long> history = latencyHistory.get(deviceId);
        return history == null ? new ArrayList<>() : new ArrayList<>(history);
    }

    @MainThread
    public int countOnline(Collection<Integer> deviceIds) {
        int online = 0;
        for (Integer id : deviceIds) {
            if (lastStatus.get(id) == DeviceStatus.ONLINE) {
                online++;
            }
        }
        return online;
    }
}

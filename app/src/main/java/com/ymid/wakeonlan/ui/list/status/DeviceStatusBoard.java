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
 * Latency and wake history remain UI-owned; SSH and Windows Agent probe snapshots
 * are synchronized because both the UI card probes and the bridge may refresh them.
 */
public final class DeviceStatusBoard {

    public static final int HISTORY_SIZE = 24;
    private static final long WAKE_WINDOW_MS = 120_000;

    private static final DeviceStatusBoard INSTANCE = new DeviceStatusBoard();

    private final Map<Integer, Deque<Long>> latencyHistory = new HashMap<>();
    private final Map<Integer, DeviceStatus> lastStatus = new HashMap<>();
    private final Map<Integer, Integer> sshStatus = new HashMap<>();
    private final Map<Integer, Integer> agentStatus = new HashMap<>();
    private final Map<Integer, Long> serviceMeasuredAt = new HashMap<>();
    private final Map<Integer, String> lastActiveAddress = new HashMap<>();
    private final Map<Integer, Long> lastActiveAddressMeasuredAt = new HashMap<>();
    // LIST and MIRROR listeners can receive the same snapshot from one shared ping run.
    // Retain the last object reference so the sample is recorded only once.
    private final Map<Integer, DeviceStatusSnapshot> lastRecordedSnapshot = new HashMap<>();
    private final Map<Integer, Long> lastRecordedSnapshotAt = new HashMap<>();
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
        long nowElapsed = SystemClock.elapsedRealtime();
        if (lastRecordedSnapshot.get(deviceId) == snapshot) {
            Long recordedAt = lastRecordedSnapshotAt.get(deviceId);
            if (recordedAt != null && nowElapsed - recordedAt < 1_000L) return false;
        }
        lastRecordedSnapshot.put(deviceId, snapshot);
        lastRecordedSnapshotAt.put(deviceId, nowElapsed);

        DeviceStatus status = snapshot.getStatus();
        boolean addressChanged = false;
        if (status == DeviceStatus.ONLINE) {
            wakeSentAt.remove(deviceId);
            Long latency = snapshot.getLatencyMs();
            if (latency != null) {
                Deque<Long> history = latencyHistory.computeIfAbsent(deviceId, id -> new ArrayDeque<>());
                history.addLast(latency);
                while (history.size() > HISTORY_SIZE) {
                    history.removeFirst();
                }
            }
            String address = snapshot.getActiveAddress();
            if (address != null && !address.trim().isEmpty()) {
                String previousAddress = lastActiveAddress.put(deviceId, address.trim());
                lastActiveAddressMeasuredAt.put(deviceId, System.currentTimeMillis());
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
            latencyHistory.remove(deviceId);
            // Keep the last confirmed address while the PC is asleep or temporarily offline.
            // It is rendered as the last-known address until a newer successful probe arrives.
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

    /** Wall-clock time of the last successful active-address measurement. */
    public synchronized long getLastActiveAddressMeasuredAt(int deviceId) {
        Long value = lastActiveAddressMeasuredAt.get(deviceId);
        return value == null ? 0L : value;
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

    @MainThread
    public List<Long> getLatencyHistory(int deviceId) {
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

package com.ymid.wakeonlan.ui.list;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiInfo;
import android.os.Build;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.widget.TextView;

import com.ymid.wakeonlan.network.DeviceNetworkProfiles;
import com.ymid.wakeonlan.persistence.models.Device;
import com.ymid.wakeonlan.persistence.models.DeviceStatus;
import com.ymid.wakeonlan.ui.list.status.DeviceStatusBoard;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Compact status strip shown only inside the home device-list screen.
 * Uses the existing device reachability board for the last confirmed dynamic IP,
 * and reuses the same verified SSH/Windows Agent results rendered by device cards.
 */
public final class DeviceStatusPanelController {
    private static final long REFRESH_INTERVAL_MS = 5_000L;

    private final Context appContext;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean refreshRunning = new AtomicBoolean(false);
    private final DeviceStatusBoard statusBoard = DeviceStatusBoard.getInstance();

    private TextView target;
    private volatile List<Device> devices = Collections.emptyList();
    private boolean started;
    private boolean destroyed;

    private final Runnable refreshRunnable = new Runnable() {
        @Override public void run() {
            refreshNow();
            if (started && !destroyed) mainHandler.postDelayed(this, REFRESH_INTERVAL_MS);
        }
    };

    public DeviceStatusPanelController(Context context, TextView target) {
        this.appContext = context.getApplicationContext();
        this.target = target;
    }

    public void setDevices(List<Device> value) {
        devices = value == null ? Collections.emptyList() : new ArrayList<>(value);
        if (started) refreshNow();
    }

    public void start() {
        if (destroyed || started) return;
        started = true;
        mainHandler.removeCallbacks(refreshRunnable);
        refreshRunnable.run();
    }

    public void stop() {
        started = false;
        mainHandler.removeCallbacks(refreshRunnable);
    }

    public void destroy() {
        stop();
        destroyed = true;
        target = null;
        executor.shutdownNow();
    }

    public void refreshNow() {
        if (!started || destroyed || target == null || !refreshRunning.compareAndSet(false, true)) return;

        // DeviceStatusBoard is intentionally main-thread-only, so take its snapshot here.
        List<DeviceSnapshot> snapshots = new ArrayList<>();
        for (Device device : devices) {
            if (device == null) continue;
            DeviceStatus status = statusBoard.getStatus(device.id);
            String activeIp = statusBoard.getLastActiveAddress(device.id);
            List<String> configured = DeviceNetworkProfiles.statusAddresses(device);
            String fallbackIp = configured.isEmpty()
                    ? (device.sshAddress == null ? "" : device.sshAddress.trim())
                    : configured.get(0);
            snapshots.add(new DeviceSnapshot(device, status,
                    activeIp == null || activeIp.trim().isEmpty() ? "" : activeIp.trim(),
                    fallbackIp, statusBoard.getSshStatus(device.id), statusBoard.getAgentStatus(device.id)));
        }

        executor.execute(() -> {
            StringBuilder output = new StringBuilder();
            try {
                output.append(wifiSummary());
                for (DeviceSnapshot snapshot : snapshots) {
                    if (output.length() > 0) output.append('\n');
                    output.append(formatDevice(snapshot));
                }
                if (snapshots.isEmpty()) {
                    output.append('\n').append("Устройства не добавлены");
                }
            } catch (Exception error) {
                if (output.length() > 0) output.append('\n');
                output.append("Статусы устройств временно недоступны");
            }

            final String rendered = output.toString();
            mainHandler.post(() -> {
                if (!destroyed && started && target != null) {
                    target.setText(rendered);
                }
                refreshRunning.set(false);
            });
        });
    }

    private String formatDevice(DeviceSnapshot snapshot) {
        Device device = snapshot.device;
        String name = TextUtils.isEmpty(device.name) ? "Устройство" : device.name.trim();

        String ip = !snapshot.activeIp.isEmpty() ? snapshot.activeIp : snapshot.fallbackIp;
        boolean confirmedIp = !snapshot.activeIp.isEmpty();
        String ipText;
        if (TextUtils.isEmpty(ip)) {
            ipText = "IP —";
        } else if (snapshot.status == DeviceStatus.OFFLINE && confirmedIp) {
            ipText = "IP " + ip + " (последний)";
        } else if (!confirmedIp) {
            ipText = "IP " + ip + " (профиль)";
        } else {
            ipText = "IP " + ip;
        }

        String deviceState = snapshot.status == DeviceStatus.ONLINE ? "В СЕТИ"
                : snapshot.status == DeviceStatus.OFFLINE ? "НЕ В СЕТИ" : "ПРОВЕРКА";

        String sshState;
        switch (snapshot.sshStatus) {
            case 1: sshState = "SSH OK"; break;
            case 2: sshState = "SSH порт открыт · вход не подтверждён"; break;
            case 0: sshState = "SSH OFFLINE"; break;
            case -1: sshState = "SSH не настроен"; break;
            default: sshState = "SSH проверка"; break;
        }

        String agentState;
        switch (snapshot.agentStatus) {
            case 1: agentState = "Agent OK"; break;
            case 2: agentState = "Agent: нет ключа"; break;
            case 3: agentState = "Agent: ключ отклонён"; break;
            case 0: agentState = "Agent OFFLINE"; break;
            case -1: agentState = "Agent не сопряжён"; break;
            default: agentState = "Agent проверка"; break;
        }

        return name + " · " + deviceState + " · " + ipText + " · " + sshState + " · " + agentState;
    }

    private String wifiSummary() {
        try {
            ConnectivityManager connectivity = (ConnectivityManager)
                    appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            Network active = connectivity == null ? null : connectivity.getActiveNetwork();
            NetworkCapabilities capabilities = active == null || connectivity == null
                    ? null : connectivity.getNetworkCapabilities(active);
            if (capabilities != null && capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                String ssid = "";
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                        && capabilities.getTransportInfo() instanceof WifiInfo) {
                    ssid = cleanSsid(((WifiInfo) capabilities.getTransportInfo()).getSSID());
                }
                if (ssid.isEmpty()) ssid = readWifiManagerSsid();
                return ssid.isEmpty() ? "Wi-Fi подключён" : "Wi-Fi · " + ssid;
            }

            WifiManager wifi = (WifiManager) appContext.getSystemService(Context.WIFI_SERVICE);
            if (wifi == null || !wifi.isWifiEnabled()) return "Wi-Fi выключен";
            WifiInfo info = wifi.getConnectionInfo();
            String ssid = info == null ? "" : cleanSsid(info.getSSID());
            return ssid.isEmpty() ? "Wi-Fi включён · нет подключения" : "Wi-Fi · " + ssid;
        } catch (Exception ignored) {
            return "Wi-Fi · состояние недоступно";
        }
    }

    private String readWifiManagerSsid() {
        try {
            WifiManager wifi = (WifiManager) appContext.getSystemService(Context.WIFI_SERVICE);
            if (wifi == null || !wifi.isWifiEnabled()) return "";
            WifiInfo info = wifi.getConnectionInfo();
            return info == null ? "" : cleanSsid(info.getSSID());
        } catch (Exception ignored) {
            return "";
        }
    }

    private String cleanSsid(String value) {
        if (value == null) return "";
        String clean = value.trim();
        if (clean.startsWith("\"") && clean.endsWith("\"") && clean.length() >= 2) {
            clean = clean.substring(1, clean.length() - 1);
        }
        if (clean.isEmpty() || "<unknown ssid>".equalsIgnoreCase(clean)
                || "0x".equalsIgnoreCase(clean)) return "";
        return clean;
    }

    private static final class DeviceSnapshot {
        final Device device;
        final DeviceStatus status;
        final String activeIp;
        final String fallbackIp;
        final int sshStatus;
        final int agentStatus;

        DeviceSnapshot(Device device, DeviceStatus status, String activeIp, String fallbackIp,
                       int sshStatus, int agentStatus) {
            this.device = device;
            this.status = status;
            this.activeIp = activeIp;
            this.fallbackIp = fallbackIp;
            this.sshStatus = sshStatus;
            this.agentStatus = agentStatus;
        }
    }
}

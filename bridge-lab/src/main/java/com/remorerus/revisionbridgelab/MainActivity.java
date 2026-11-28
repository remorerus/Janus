package com.remorerus.revisionbridgelab;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ServerHandshake;
import org.json.JSONObject;

import java.net.URI;

public final class MainActivity extends Activity {
    private TextView status;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(28, 36, 28, 28);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        status = new TextView(this);
        status.setTextSize(18);
        status.setText("RE:Vision — лаборатория команд\nПроверяю службу…");
        root.addView(status);
        addButton(root, "Запустить / восстановить службу", this::startServiceAndCheck);
        addButton(root, "Включить управление Wi-Fi (спец. возможности)",
                () -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        addButton(root, "Разрешить чтение имени Wi-Fi", this::requestWifiPermission);
        addButton(root, "Проверить канал и Wi-Fi", () -> sendCommand("status", null));
        addButton(root, "Подключиться к Studio", () -> sendCommand("connect_wifi", "Studio"));
        addButton(root, "Подключиться к Local_Network_5G", () -> sendCommand("connect_wifi", "Local_Network_5G"));
        addButton(root, "Включить Wi-Fi", () -> sendCommand("wifi_enable", null));
        addButton(root, "Выключить Wi-Fi", () -> sendCommand("wifi_disable", null));
        addButton(root, "Открыть настройки Wi-Fi", () -> sendCommand("open_wifi_settings", null));
        addButton(root, "Открыть Janus", () -> sendCommand("open_janus", null));
        addButton(root, "Остановить службу", () -> {
            stopService(new Intent(this, LocalBridgeService.class));
            status.setText("Служба остановлена.");
        });
        TextView note = new TextView(this);
        note.setText("\nЛокальный канал: 127.0.0.1:38763\nАвтоматический выбор сетей и переключение Wi-Fi требуют вручную включённой службы специальных возможностей. Пароль и системные подтверждения вводятся пользователем.");
        root.addView(note);
        setContentView(root);
        startServiceAndCheck();
    }

    private void requestWifiPermission() {
        if (Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, 401);
        } else {
            status.setText("Разрешение на чтение имени Wi-Fi уже предоставлено.");
        }
    }

    private void startServiceAndCheck() {
        try {
            Intent i = new Intent(this, LocalBridgeService.class);
            i.setAction(LocalBridgeService.ACTION_START);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
            status.setText("Запускаю Foreground Service…");
            status.postDelayed(() -> sendCommand("status", null), 1200);
        } catch (Exception e) {
            status.setText("Не удалось запустить службу: " + e.getMessage());
        }
    }

    private void addButton(LinearLayout root, String label, Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        root.addView(b);
        b.setOnClickListener(v -> action.run());
    }

    private void sendCommand(String command, String network) {
        status.setText("Команда: " + command + "…");
        new Thread(() -> {
            WebSocketClient client = null;
            try {
                client = new WebSocketClient(new URI("ws://127.0.0.1:38763/bridge?token="
                        + LocalBridgeService.LAB_TOKEN)) {
                    @Override public void onOpen(ServerHandshake handshake) {
                        try {
                            JSONObject request = new JSONObject();
                            request.put("type", "command");
                            request.put("command", command);
                            if (network != null) request.put("network", network);
                            send(request.toString());
                        } catch (Exception e) {
                            runOnUiThread(() -> status.setText("Ошибка формирования команды: " + e.getMessage()));
                        }
                    }
                    @Override public void onMessage(String message) {
                        runOnUiThread(() -> status.setText("Ответ Android:\n" + message));
                        close();
                    }
                    @Override public void onClose(int code, String reason, boolean remote) {}
                    @Override public void onError(Exception ex) {
                        runOnUiThread(() -> status.setText("Ошибка WebSocket: " + ex.getMessage()));
                    }
                };
                boolean connected = client.connectBlocking(6, java.util.concurrent.TimeUnit.SECONDS);
                if (!connected) runOnUiThread(() -> status.setText("Нет соединения: служба или WebSocket не отвечают."));
            } catch (Exception e) {
                String message = e.getMessage();
                runOnUiThread(() -> status.setText("Ошибка: " + message));
            }
        }, "bridge-lab-client").start();
    }
}
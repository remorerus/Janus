package com.remorerus.revisionbridgelab;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ServerHandshake;
import org.json.JSONObject;

import java.net.URI;

public final class MainActivity extends Activity {
    private TextView status;
    private int dp(float value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        BridgeDiag.init(this);
        BridgeDiag.log("MAIN_ACTIVITY_CREATE", "serviceFlagBefore=" + BridgeDiag.isServiceAlive());
        getWindow().setStatusBarColor(Color.rgb(16, 21, 29));
        getWindow().setNavigationBarColor(Color.rgb(16, 21, 29));
        if (Build.VERSION.SDK_INT >= 23) {
            getWindow().getDecorView().setSystemUiVisibility(0);
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(12), dp(16), dp(10));
        root.setBackgroundColor(Color.rgb(16, 21, 29));

        TextView heading = new TextView(this);
        heading.setText("RE:Vision — лаборатория команд");
        heading.setTextColor(Color.rgb(239, 244, 250));
        heading.setTextSize(19);
        heading.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        heading.setPadding(dp(2), dp(2), dp(2), dp(10));
        root.addView(heading, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // Status has its own bounded scroll area: long JSON and diagnostics cannot
        // push the command controls off-screen.
        ScrollView statusScroll = new ScrollView(this);
        statusScroll.setFillViewport(false);
        statusScroll.setVerticalScrollBarEnabled(true);
        statusScroll.setBackground(cardBackground());
        status = new TextView(this);
        status.setTextColor(Color.rgb(225, 232, 241));
        status.setTextSize(13);
        status.setLineSpacing(dp(2), 1.0f);
        status.setPadding(dp(12), dp(10), dp(12), dp(10));
        status.setText("Проверяю службу…");
        statusScroll.addView(status);
        LinearLayout.LayoutParams statusParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(112));
        statusParams.bottomMargin = dp(10);
        root.addView(statusScroll, statusParams);

        // The command list scrolls independently and always retains its own space.
        ScrollView commandsScroll = new ScrollView(this);
        commandsScroll.setFillViewport(false);
        commandsScroll.setVerticalScrollBarEnabled(true);
        LinearLayout commands = new LinearLayout(this);
        commands.setOrientation(LinearLayout.VERTICAL);
        commands.setPadding(0, 0, 0, dp(4));
        addButton(commands, "Запустить / восстановить службу", this::startServiceAndCheck);
        addButton(commands, "Включить управление Wi-Fi (спец. возможности)",
                () -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        addButton(commands, "Разрешить чтение имени Wi-Fi", this::requestWifiPermission);
        addButton(commands, "Проверить канал и Wi-Fi", () -> sendCommand("status", null));
        addButton(commands, "Подключиться к Studio", () -> sendCommand("connect_wifi", "Studio"));
        addButton(commands, "Подключиться к Local_Network_5G", () -> sendCommand("connect_wifi", "Local_Network_5G"));
        addButton(commands, "Включить Wi-Fi", () -> sendCommand("wifi_enable", null));
        addButton(commands, "Выключить Wi-Fi", () -> sendCommand("wifi_disable", null));
        addButton(commands, "Открыть настройки Wi-Fi", () -> sendCommand("open_wifi_settings", null));
        addButton(commands, "Открыть Janus", () -> sendCommand("open_janus", null));
        addButton(commands, "Журнал диагностики", () -> startActivity(new Intent(this, DiagViewerActivity.class)));
        addButton(commands, "Остановить службу", () -> {
            stopService(new Intent(this, LocalBridgeService.class));
            status.setText("Служба остановлена.");
            statusScroll.scrollTo(0, 0);
        });
        commandsScroll.addView(commands);
        root.addView(commandsScroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1.0f));

        TextView note = new TextView(this);
        note.setText("Локальный канал: 127.0.0.1:38763  •  Автоматический выбор сетей требует включённой службы специальных возможностей. Пароли и системные подтверждения вводятся пользователем.");
        note.setTextColor(Color.rgb(151, 163, 179));
        note.setTextSize(10);
        note.setPadding(dp(2), dp(8), dp(2), 0);
        root.addView(note, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        setContentView(root);
        startServiceAndCheck();
    }

    private GradientDrawable cardBackground() {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(Color.rgb(28, 36, 48));
        shape.setCornerRadius(dp(10));
        shape.setStroke(dp(1), Color.rgb(54, 66, 82));
        return shape;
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
            BridgeDiag.log("ACTIVITY_START_SERVICE", "serviceFlagBefore=" + BridgeDiag.isServiceAlive());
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
        b.setAllCaps(false);
        b.setTextSize(13);
        b.setTextColor(Color.rgb(231, 238, 247));
        b.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        b.setPadding(dp(12), 0, dp(12), 0);
        b.setMinHeight(dp(44));
        b.setBackground(cardBackground());
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(46));
        params.bottomMargin = dp(6);
        root.addView(b, params);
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
                        String readable = message;
                        try {
                            readable = new JSONObject(message).toString(2);
                        } catch (Exception ignored) {
                            // Preserve non-JSON diagnostic responses as received.
                        }
                        final String displayMessage = readable;
                        runOnUiThread(() -> status.setText("Ответ Android:\n" + displayMessage));
                        close();
                    }
                    @Override public void onClose(int code, String reason, boolean remote) {}
                    @Override public void onError(Exception ex) {
                        runOnUiThread(() -> status.setText("Ошибка WebSocket: " + ex.getMessage()));
                    }
                };
                client.addHeader("X-RBL-Client", "mainactivity");
                boolean connected = client.connectBlocking(6, java.util.concurrent.TimeUnit.SECONDS);
                if (!connected) runOnUiThread(() -> status.setText("Нет соединения: служба или WebSocket не отвечают."));
            } catch (Exception e) {
                String message = e.getMessage();
                runOnUiThread(() -> status.setText("Ошибка: " + message));
            }
        }, "bridge-lab-client").start();
    }
}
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
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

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
        if (Build.VERSION.SDK_INT >= 23) getWindow().getDecorView().setSystemUiVisibility(0);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(12), dp(16), dp(10));
        root.setBackgroundColor(Color.rgb(16, 21, 29));

        TextView heading = new TextView(this);
        heading.setText("RE:Vision Bridge Lab");
        heading.setTextColor(Color.rgb(239, 244, 250));
        heading.setTextSize(19);
        heading.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        heading.setPadding(dp(2), dp(2), dp(2), dp(10));
        root.addView(heading, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        ScrollView statusScroll = new ScrollView(this);
        statusScroll.setFillViewport(false);
        statusScroll.setVerticalScrollBarEnabled(true);
        statusScroll.setBackground(cardBackground());
        status = new TextView(this);
        status.setTextColor(Color.rgb(225, 232, 241));
        status.setTextSize(13);
        status.setLineSpacing(dp(2), 1.0f);
        status.setPadding(dp(12), dp(10), dp(12), dp(10));
        status.setText("Режим виджетов выключен. Включи его голосовой командой RE:Vision или кнопкой ниже.");
        statusScroll.addView(status);
        LinearLayout.LayoutParams statusParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1.0f);
        statusParams.bottomMargin = dp(10);
        root.addView(statusScroll, statusParams);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.VERTICAL);
        actions.setPadding(0, 0, 0, dp(4));
        addButton(actions, "Запустить / восстановить локальную службу", this::startServiceAndCheck);
        addButton(actions, "Разрешить чтение имени Wi-Fi", this::requestWifiPermission);
        addButton(actions, "Журнал диагностики",
                () -> startActivity(new Intent(this, DiagViewerActivity.class)));
        addButton(actions, "Остановить службу", () -> {
            stopService(new Intent(this, LocalBridgeService.class));
            status.setText("Локальная служба остановлена.");
        });
        root.addView(actions, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView note = new TextView(this);
        note.setText("Только локальный статус и данные виджетов. Голосовые и произвольные команды не принимаются.");
        note.setTextColor(Color.rgb(151, 163, 179));
        note.setTextSize(10);
        note.setPadding(dp(2), dp(8), dp(2), 0);
        root.addView(note, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        setContentView(root);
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
            status.setText("Разрешение на чтение имени Wi-Fi уже предоставлено.\n\n");
            refreshLocalStatus();
        }
    }

    private void startServiceAndCheck() {
        try {
            BridgeDiag.log("ACTIVITY_START_SERVICE", "serviceFlagBefore=" + BridgeDiag.isServiceAlive());
            Intent intent = new Intent(this, LocalBridgeService.class);
            intent.setAction(LocalBridgeService.ACTION_START);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent); else startService(intent);
            status.setText("Запускаю локальную службу…");
            status.postDelayed(this::refreshLocalStatus, 1200L);
        } catch (Exception e) {
            status.setText("Не удалось запустить локальную службу: " + e.getMessage());
        }
    }

    private void refreshLocalStatus() {
        new Thread(() -> {
            String result;
            try {
                JSONObject health = new JSONObject(readLocalEndpoint("/health"));
                JSONObject wifi = new JSONObject(readLocalEndpoint("/wifi/status"));
                JSONObject snapshot = new JSONObject();
                snapshot.put("service", health.optString("service", "RevisionBridgeLab"));
                snapshot.put("ok", health.optBoolean("ok"));
                snapshot.put("httpPort", health.optInt("httpPort"));
                snapshot.put("webSocketPort", health.optInt("webSocketPort"));
                snapshot.put("wifi", wifi);
                result = snapshot.toString(2);
            } catch (Exception e) {
                result = "Локальный канал пока недоступен: " + e.getClass().getSimpleName()
                        + (e.getMessage() == null ? "" : " — " + e.getMessage());
            }
            final String display = result;
            runOnUiThread(() -> status.setText(display));
        }, "bridge-lab-local-status").start();
    }

    private String readLocalEndpoint(String path) throws Exception {
        HttpURLConnection connection = (HttpURLConnection)
                new URL("http://127.0.0.1:38764" + path).openConnection();
        connection.setRequestMethod("GET");
        connection.setConnectTimeout(1500);
        connection.setReadTimeout(2500);
        try {
            int code = connection.getResponseCode();
            if (code < 200 || code >= 300) throw new IllegalStateException("HTTP " + code);
            try (InputStream input = connection.getInputStream();
                 ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[1024];
                int count;
                while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
                return output.toString("UTF-8");
            }
        } finally {
            connection.disconnect();
        }
    }

    private void addButton(LinearLayout root, String label, Runnable action) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(13);
        button.setTextColor(Color.rgb(231, 238, 247));
        button.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        button.setPadding(dp(12), 0, dp(12), 0);
        button.setMinHeight(dp(44));
        button.setBackground(cardBackground());
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(46));
        params.bottomMargin = dp(6);
        root.addView(button, params);
        button.setOnClickListener(v -> action.run());
    }
}

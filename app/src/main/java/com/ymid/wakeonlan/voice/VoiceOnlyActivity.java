package com.ymid.wakeonlan.voice;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Small setup/status screen for the voice-only RE:Vision package.
 * All device operations are performed by the AIUI voice agent through Voice Bridge.
 */
public final class VoiceOnlyActivity extends Activity {
    private static final int BACKGROUND = Color.rgb(8, 14, 11);
    private static final int FOREGROUND = Color.rgb(221, 246, 229);
    private static final int ACCENT = Color.rgb(104, 235, 154);

    private TextView accessibilityStatus;
    private TextView bridgeStatus;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        getWindow().setStatusBarColor(BACKGROUND);
        getWindow().setNavigationBarColor(BACKGROUND);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setGravity(Gravity.CENTER_HORIZONTAL);
        content.setPadding(dp(22), dp(22), dp(22), dp(22));
        content.setBackgroundColor(BACKGROUND);

        TextView title = new TextView(this);
        title.setText("RE:Vision");
        title.setTextColor(ACCENT);
        title.setTextSize(25);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        title.setGravity(Gravity.CENTER);
        content.addView(title, matchWrap());

        TextView subtitle = new TextView(this);
        subtitle.setText("Голосовое управление");
        subtitle.setTextColor(FOREGROUND);
        subtitle.setTextSize(17);
        subtitle.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams subtitleParams = matchWrap();
        subtitleParams.topMargin = dp(5);
        content.addView(subtitle, subtitleParams);

        accessibilityStatus = statusText();
        LinearLayout.LayoutParams statusParams = matchWrap();
        statusParams.topMargin = dp(26);
        content.addView(accessibilityStatus, statusParams);

        bridgeStatus = statusText();
        LinearLayout.LayoutParams bridgeParams = matchWrap();
        bridgeParams.topMargin = dp(12);
        content.addView(bridgeStatus, bridgeParams);

        TextView recoveryStatus = statusText();
        recoveryStatus.setText("Резервный канал: 127.0.0.1:38762");
        LinearLayout.LayoutParams recoveryParams = matchWrap();
        recoveryParams.topMargin = dp(12);
        content.addView(recoveryStatus, recoveryParams);

        Button settingsButton = new Button(this);
        settingsButton.setText("Открыть настройки специальных возможностей");
        settingsButton.setAllCaps(false);
        settingsButton.setOnClickListener(this::openAccessibilitySettings);
        LinearLayout.LayoutParams buttonParams = matchWrap();
        buttonParams.topMargin = dp(28);
        content.addView(settingsButton, buttonParams);

        TextView hint = new TextView(this);
        hint.setText("Включите RE:Vision Voice Bridge в системном списке и вернитесь сюда. Команды устройствам выполняются голосовым агентом.");
        hint.setTextColor(FOREGROUND);
        hint.setTextSize(13);
        hint.setGravity(Gravity.CENTER);
        hint.setLineSpacing(dp(3), 1.0f);
        LinearLayout.LayoutParams hintParams = matchWrap();
        hintParams.topMargin = dp(18);
        content.addView(hint, hintParams);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(BACKGROUND);
        scroll.addView(content);
        setContentView(scroll);

        refreshStatus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshStatus();
    }

    private TextView statusText() {
        TextView view = new TextView(this);
        view.setTextColor(FOREGROUND);
        view.setTextSize(15);
        view.setGravity(Gravity.CENTER);
        view.setLineSpacing(dp(2), 1.0f);
        return view;
    }

    private void refreshStatus() {
        if (accessibilityStatus == null || bridgeStatus == null) return;

        boolean enabled = VoiceBridgeAccessibilityService.isAccessibilityEnabled(this);
        boolean connected = VoiceBridgeAccessibilityService.isServiceConnected();
        boolean running = VoiceBridgeAccessibilityService.isMainServerRunning();

        accessibilityStatus.setText("Служба Accessibility: " + (enabled ? "включена" : "не включена"));
        if (enabled && connected && running) {
            bridgeStatus.setText("Voice Bridge: активен (127.0.0.1:38761)");
        } else if (enabled) {
            bridgeStatus.setText("Voice Bridge: служба включена, канал запускается");
        } else {
            bridgeStatus.setText("Voice Bridge: ожидает включения службы");
        }
    }

    private void openAccessibilitySettings(View ignored) {
        try {
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
        } catch (ActivityNotFoundException | SecurityException error) {
            accessibilityStatus.setText("Не удалось открыть системные настройки Accessibility");
        }
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}

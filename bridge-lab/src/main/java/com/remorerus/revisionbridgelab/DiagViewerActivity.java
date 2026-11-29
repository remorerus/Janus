package com.remorerus.revisionbridgelab;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Process;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Shows the persisted journal. It never starts LocalBridgeService and never touches the
 * WebSocket, so the journal can be read before Bridge Lab is "repaired" by opening it.
 */
public final class DiagViewerActivity extends Activity {
    private static final int TAIL_CHARS = 6000;
    private TextView log;
    private ScrollView scroll;

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        BridgeDiag.init(this);
        getWindow().setStatusBarColor(Color.rgb(16, 21, 29));
        getWindow().setNavigationBarColor(Color.rgb(16, 21, 29));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(12), dp(16), dp(10));
        root.setBackgroundColor(Color.rgb(16, 21, 29));

        TextView heading = new TextView(this);
        heading.setText("Журнал диагностики Bridge Lab");
        heading.setTextColor(Color.rgb(239, 244, 250));
        heading.setTextSize(19);
        heading.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        heading.setPadding(dp(2), dp(2), dp(2), dp(8));
        root.addView(heading, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        Button refresh = new Button(this);
        refresh.setText("Обновить журнал");
        refresh.setAllCaps(false);
        refresh.setTextSize(13);
        refresh.setTextColor(Color.rgb(231, 238, 247));
        refresh.setBackground(card());
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(46));
        bp.bottomMargin = dp(8);
        root.addView(refresh, bp);

        // The journal has its own scroll area and takes the remaining height.
        scroll = new ScrollView(this);
        scroll.setBackground(card());
        scroll.setVerticalScrollBarEnabled(true);
        log = new TextView(this);
        log.setTextColor(Color.rgb(200, 208, 216));
        log.setTextSize(13);
        log.setTypeface(Typeface.MONOSPACE);
        log.setTextIsSelectable(true);
        log.setPadding(dp(12), dp(10), dp(12), dp(10));
        scroll.addView(log);
        root.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1.0f));

        refresh.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { reload(); }
        });
        setContentView(root);
        reload();
    }

    private GradientDrawable card() {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(Color.rgb(28, 36, 48));
        shape.setCornerRadius(dp(10));
        shape.setStroke(dp(1), Color.rgb(54, 66, 82));
        return shape;
    }

    private void reload() {
        log.setText("Читаю журнал…");
        new Thread(new Runnable() {
            @Override public void run() {
                // Snapshot taken NOW, in this process, without starting the service.
                long tcp = BridgeDiag.probeTcp(800);
                final String now = "СЕЙЧАС: pid=" + Process.myPid()
                        + " serviceFlagInThisProcess=" + BridgeDiag.isServiceAlive()
                        + " tcpConnectMs=" + tcp + (tcp < 0 ? " (порт не принимает)" : "")
                        + "\n------------------------------\n";
                final String text = BridgeDiag.readTail(DiagViewerActivity.this, TAIL_CHARS);
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        log.setText(now + (text.isEmpty() ? "(журнал пуст)" : text));
                        scroll.post(new Runnable() {
                            @Override public void run() { scroll.fullScroll(View.FOCUS_DOWN); }
                        });
                    }
                });
            }
        }, "diag-viewer-reload").start();
    }
}

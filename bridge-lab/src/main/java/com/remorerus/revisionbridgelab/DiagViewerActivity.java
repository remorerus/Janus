package com.remorerus.revisionbridgelab;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.provider.DocumentsContract;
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
import android.widget.Toast;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Shows and exports the persisted journal. It never starts LocalBridgeService.
 */
public final class DiagViewerActivity extends Activity {
    // The journal is bounded to two files of 512 KiB each.
    private static final int MAX_JOURNAL_CHARS = 1100000;
    private TextView log;
    private ScrollView scroll;
    private static final int CREATE_JOURNAL_REQUEST = 4721;
    private String pendingJournalForZip;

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

        Button refresh = makeButton("Обновить журнал");
        LinearLayout.LayoutParams fullButton = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(44));
        fullButton.bottomMargin = dp(6);
        root.addView(refresh, fullButton);

        LinearLayout copyRow = new LinearLayout(this);
        copyRow.setOrientation(LinearLayout.HORIZONTAL);
        Button copyAll = makeButton("Скопировать всё");
        Button copyJson = makeButton("Скопировать JSON");
        LinearLayout.LayoutParams half = new LinearLayout.LayoutParams(0, dp(44), 1f);
        half.rightMargin = dp(4);
        copyRow.addView(copyAll, half);
        LinearLayout.LayoutParams half2 = new LinearLayout.LayoutParams(0, dp(44), 1f);
        half2.leftMargin = dp(4);
        copyRow.addView(copyJson, half2);
        LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rowParams.bottomMargin = dp(8);
        root.addView(copyRow, rowParams);

        Button saveZip = makeButton("Сохранить журнал ZIP");
        LinearLayout.LayoutParams exportParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(44));
        exportParams.bottomMargin = dp(8);
        root.addView(saveZip, exportParams);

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
        copyAll.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { copyJournal(false); }
        });
        copyJson.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { copyJournal(true); }
        });
        saveZip.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { saveJournalZip(); }
        });

        setContentView(root);
        reload();
    }

    private Button makeButton(String label) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(13);
        b.setTextColor(Color.rgb(231, 238, 247));
        b.setBackground(card());
        return b;
    }

    private GradientDrawable card() {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(Color.rgb(28, 36, 48));
        shape.setCornerRadius(dp(10));
        shape.setStroke(dp(1), Color.rgb(54, 66, 82));
        return shape;
    }

    private String readCompleteJournal() {
        // readTail joins the rotated file (.1) and the active file in chronological order.
        return BridgeDiag.readTail(this, MAX_JOURNAL_CHARS);
    }

    private void copyJournal(boolean asJson) {
        final String journal = readCompleteJournal();
        if (journal.isEmpty()) {
            Toast.makeText(this, "Журнал пока пуст", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            String output = asJson ? toJson(journal) : journal;
            ClipboardManager clipboard =
                    (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            clipboard.setPrimaryClip(ClipData.newPlainText(
                    asJson ? "Bridge Lab journal JSON" : "Bridge Lab journal", output));
            Toast.makeText(this,
                    asJson ? "Полный журнал JSON скопирован" : "Полный журнал скопирован",
                    Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            Toast.makeText(this, "Не удалось скопировать: " + e.getMessage(),
                    Toast.LENGTH_LONG).show();
        }
    }

    private void saveJournalZip() {
        final String journal = readCompleteJournal();
        if (journal.isEmpty()) {
            Toast.makeText(this, "Журнал пока пуст", Toast.LENGTH_SHORT).show();
            return;
        }
        pendingJournalForZip = journal;
        String stamp = new java.text.SimpleDateFormat(
                "yyyyMMdd-HHmmss", java.util.Locale.US).format(new java.util.Date());
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/zip");
        intent.putExtra(Intent.EXTRA_TITLE, "BridgeLab-journal-" + stamp + ".zip");
        // Open the Android file picker directly in the shared Download folder.
        Uri downloads = DocumentsContract.buildDocumentUri(
                "com.android.externalstorage.documents", "primary:Download");
        intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, downloads);
        try {
            startActivityForResult(intent, CREATE_JOURNAL_REQUEST);
        } catch (Exception e) {
            pendingJournalForZip = null;
            Toast.makeText(this, "Не удалось открыть сохранение файла: " + e.getMessage(),
                    Toast.LENGTH_LONG).show();
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != CREATE_JOURNAL_REQUEST) return;
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            pendingJournalForZip = null;
            Toast.makeText(this, "Сохранение отменено", Toast.LENGTH_SHORT).show();
            return;
        }
        final String journal = pendingJournalForZip;
        pendingJournalForZip = null;
        if (journal == null || journal.isEmpty()) {
            Toast.makeText(this, "Журнал не удалось подготовить", Toast.LENGTH_LONG).show();
            return;
        }
        try {
            OutputStream output = getContentResolver().openOutputStream(data.getData());
            if (output == null) throw new java.io.IOException("Не удалось открыть файл");
            try (ZipOutputStream zip = new ZipOutputStream(output)) {
                addZipEntry(zip, "bridge-diag.txt", journal);
                addZipEntry(zip, "bridge-diag.json", toJson(journal));
                zip.finish();
            }
            Toast.makeText(this,
                    "ZIP с TXT и JSON сохранён. Открой Rokid Shell → Download на ПК.",
                    Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            Toast.makeText(this, "Ошибка сохранения архива: " + e.getMessage(),
                    Toast.LENGTH_LONG).show();
        }
    }

    private void addZipEntry(ZipOutputStream zip, String name, String content)
            throws java.io.IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    private String toJson(String journal) throws Exception {
        JSONArray entries = new JSONArray();
        String[] lines = journal.split("\\r?\\n");
        for (String line : lines) {
            if (line.trim().isEmpty()) continue;
            JSONObject item = new JSONObject();
            item.put("raw", line);
            String[] p = line.split(" ", 6);
            if (p.length >= 6) {
                item.put("date", p[0]);
                item.put("time", p[1]);
                item.put("pid", valueAfterEquals(p[2]));
                item.put("elapsedRealtimeMs", valueAfterEquals(p[3]));
                item.put("uptimeMs", valueAfterEquals(p[4]));
                String[] eventAndDetail = p[5].split(" ", 2);
                item.put("event", eventAndDetail[0]);
                item.put("detail", eventAndDetail.length > 1 ? eventAndDetail[1] : "");
            } else {
                item.put("event", "UNPARSED");
            }
            entries.put(item);
        }
        JSONObject root = new JSONObject();
        root.put("applicationId", "com.remorerus.revisionbridgelab");
        root.put("format", "Bridge Lab diagnostic journal v0.3+");
        root.put("entryCount", entries.length());
        root.put("entries", entries);
        return root.toString(2);
    }

    private String valueAfterEquals(String value) {
        int i = value.indexOf('=');
        return i >= 0 ? value.substring(i + 1) : value;
    }

    private void reload() {
        log.setText("Читаю журнал…");
        new Thread(new Runnable() {
            @Override public void run() {
                long tcp = BridgeDiag.probeTcp(800);
                final String now = "СЕЙЧАС: pid=" + Process.myPid()
                        + " serviceFlagInThisProcess=" + BridgeDiag.isServiceAlive()
                        + " tcpConnectMs=" + tcp + (tcp < 0 ? " (порт не принимает)" : "")
                        + "\n------------------------------\n";
                final String text = readCompleteJournal();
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

package com.ymid.revision.commandmanager;

import android.app.AlertDialog;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.ArrayAdapter;
import android.widget.Spinner;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;


import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Native command catalogue editor. It edits metadata only; it never executes commands.
 * The same versioned JSON document is used by the Windows editor.
 */
public final class CommandManagerActivity extends AppCompatActivity {
    private static final int REQUEST_EXPORT = 4101;
    private static final int REQUEST_IMPORT = 4102;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private LinearLayout list;
    private TextView status;
    private JsonObject registry = emptyRegistry();
    private JsonArray wifiMappings = new JsonArray();
    private final java.util.ArrayList<String> trustedSsids = new java.util.ArrayList<>();
    private String trustedSsidSummary = "Доверенные SSID: загружаются…";
    private String visibleSsidSummary = "Системные сети: загружаются…";

    private static JsonObject emptyRegistry() {
        JsonObject root = new JsonObject();
        root.addProperty("schemaVersion", 1);
        root.addProperty("revision", 0);
        root.addProperty("updatedAt", 0);
        root.add("commands", new JsonArray());
        return root;
    }

    @Override protected void onCreate(@Nullable Bundle state) {
        super.onCreate(state);
        setTitle("Менеджер команд");
        buildScreen();
        refresh();
    }

    private void buildScreen() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);
        int pad = dp(16);
        root.setPadding(pad, pad, pad, pad);
        scroll.addView(root);

        TextView heading = new TextView(this);
        heading.setText("Команды RE:Vision");
        heading.setTextColor(Color.WHITE);
        heading.setTextSize(23);
        heading.setTypeface(null, android.graphics.Typeface.BOLD);
        root.addView(heading);

        status = new TextView(this);
        status.setText("Подключение к Voice Bridge…");
        status.setTextColor(Color.WHITE);
        status.setTextSize(14);
        status.setPadding(0, dp(8), 0, dp(8));
        root.addView(status);

        Button reload = new Button(this);
        styleButton(reload);
        reload.setText("Обновить каталог и списки SSID");
        reload.setOnClickListener(v -> refresh());
        root.addView(reload);

        Button add = new Button(this);
        styleButton(add);
        add.setText("Добавить команду");
        add.setOnClickListener(v -> editCommand(null));
        root.addView(add);

        Button wifiNames = new Button(this);
        styleButton(wifiNames);
        wifiNames.setText("Имена команд для Wi-Fi");
        wifiNames.setOnClickListener(v -> showWifiMappings());
        root.addView(wifiNames);

        Button export = new Button(this);
        styleButton(export);
        export.setText("Экспорт каталога для Windows");
        export.setOnClickListener(v -> chooseExport());
        root.addView(export);
        Button importFile = new Button(this);
        styleButton(importFile);
        importFile.setText("Импорт каталога с ПК");
        importFile.setOnClickListener(v -> chooseImport());
        root.addView(importFile);

        TextView ssids = new TextView(this);
        ssids.setTextColor(Color.WHITE);
        ssids.setTextSize(12);
        ssids.setPadding(0, dp(8), 0, dp(12));
        ssids.setText(trustedSsidSummary + "\n" + visibleSsidSummary);
        root.addView(ssids);
        ssidView = ssids;

        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setBackgroundColor(Color.BLACK);
        root.addView(list);

        setContentView(scroll);
    }

    private TextView ssidView;

    private void chooseExport() {
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/json");
        intent.putExtra(Intent.EXTRA_TITLE, "revision-command-registry.json");
        startActivityForResult(intent, REQUEST_EXPORT);
    }

    private void chooseImport() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/json");
        startActivityForResult(intent, REQUEST_IMPORT);
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        if (requestCode == REQUEST_EXPORT) {
            JsonObject snapshot = registry.deepCopy();
            snapshot.remove("ok");
            io.execute(() -> {
                try (OutputStream output = getContentResolver().openOutputStream(uri, "w")) {
                    if (output == null) throw new IllegalStateException("Не удалось открыть файл для записи");
                    output.write(snapshot.toString().getBytes(StandardCharsets.UTF_8));
                    output.flush();
                    runOnUiThread(() -> status.setText("Каталог экспортирован. Этот JSON можно открыть в Windows-редакторе."));
                } catch (Exception e) {
                    runOnUiThread(() -> status.setText("Ошибка экспорта: " + safeMessage(e)));
                }
            });
        } else if (requestCode == REQUEST_IMPORT) {
            AlertDialog importDialog = new AlertDialog.Builder(this)
                    .setTitle("Заменить каталог?")
                    .setMessage("Выбранный JSON заменит текущий каталог команд на очках. Перед импортом при необходимости экспортируй резервную копию.")
                    .setNegativeButton("Отмена", null)
                    .setPositiveButton("Импортировать", (dialog, which) -> {
                        io.execute(() -> {
                try (InputStream input = getContentResolver().openInputStream(uri);
                     ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
                    if (input == null) throw new IllegalStateException("Не удалось открыть выбранный файл");
                    byte[] buffer = new byte[4096];
                    int count;
                    while ((count = input.read(buffer)) != -1) {
                        bytes.write(buffer, 0, count);
                        if (bytes.size() > 65536) throw new IllegalArgumentException("Файл больше 64 КиБ");
                    }
                    JsonObject imported = JsonParser.parseString(
                            new String(bytes.toByteArray(), StandardCharsets.UTF_8)).getAsJsonObject();
                    if (!imported.has("schemaVersion") || imported.get("schemaVersion").getAsInt() != 1
                            || !imported.has("commands") || !imported.get("commands").isJsonArray()) {
                        throw new IllegalArgumentException("Неподдерживаемая схема каталога");
                    }
                    JsonObject saved = RegistryClient.writeCommandRegistryLocal(
                            CommandManagerActivity.this, imported.toString());
                    if (!saved.has("ok") || !saved.get("ok").getAsBoolean())
                        throw new IllegalArgumentException(saved.has("error") ? saved.get("error").getAsString() : "Не удалось сохранить каталог");
                    runOnUiThread(() -> {
                        registry = saved;
                        registry.remove("ok");
                        status.setText("Импортировано записей: " + registry.getAsJsonArray("commands").size()
                                + ". Ревизия: " + registry.get("revision").getAsLong());
                        renderCommands();
                    });
                } catch (Exception e) {
                    runOnUiThread(() -> status.setText("Ошибка импорта: " + safeMessage(e)));
                        }
                    });
                    }).create();
            importDialog.setOnShowListener(v -> styleDialog(importDialog));
            importDialog.show();
        }
    }

    private void refresh() {
        status.setText("Читаю каталог и SSID из RE:Vision…");
        io.execute(() -> {
            try {
                JsonObject doc = RegistryClient.readCommandRegistryLocal(this);
                if (!doc.has("ok") || !doc.get("ok").getAsBoolean())
                    throw new IllegalStateException(doc.has("error") ? doc.get("error").getAsString()
                            : "Не удалось прочитать локальный каталог");
                JsonObject trustedResponse = RegistryClient.trustedWifiNetworksLocal(this);
                String trustedText = formatNetworks("Доверенные RE:Vision", trustedResponse);
                String visibleText = formatNetworks("Видимые системные сети",
                        RegistryClient.wifiNetworksLocal(this));
                JsonObject mappingsResponse = RegistryClient.readWifiCommandNamesLocal(this);
                if (!mappingsResponse.has("ok") || !mappingsResponse.get("ok").getAsBoolean())
                    throw new IllegalStateException(mappingsResponse.has("error") ? mappingsResponse.get("error").getAsString()
                            : "Не удалось прочитать имена команд Wi-Fi");
                JsonArray loadedMappings = mappingsResponse.has("mappings")
                        ? mappingsResponse.getAsJsonArray("mappings") : new JsonArray();
                java.util.ArrayList<String> loadedTrusted = new java.util.ArrayList<>();
                if (trustedResponse.has("networks") && trustedResponse.get("networks").isJsonArray()) {
                    for (JsonElement row : trustedResponse.getAsJsonArray("networks"))
                        if (row.isJsonObject() && row.getAsJsonObject().has("ssid"))
                            loadedTrusted.add(row.getAsJsonObject().get("ssid").getAsString());
                }
                runOnUiThread(() -> {
                    registry = doc;
                    registry.remove("ok");
                    trustedSsidSummary = trustedText;
                    visibleSsidSummary = visibleText;
                    wifiMappings = loadedMappings;
                    trustedSsids.clear();
                    trustedSsids.addAll(loadedTrusted);
                    ssidView.setText(trustedSsidSummary + "\n" + visibleSsidSummary);
                    status.setText("Каталог загружен. Версия схемы: "
                            + registry.get("schemaVersion").getAsInt()
                            + ", записей: " + registry.getAsJsonArray("commands").size()
                            + ", ревизия: " + registry.get("revision").getAsLong());
                    renderCommands();
                });
            } catch (Exception e) {
                runOnUiThread(() -> status.setText("Не удалось загрузить локальный каталог: " + safeMessage(e)
                        + ". Данные не изменены."));
            }
        });
    }

    private String formatNetworks(String label, JsonObject response) {
        if (response != null && response.has("error")) {
            String detail = response.has("message") ? response.get("message").getAsString()
                    : response.get("error").getAsString();
            return label + ": " + detail;
        }
        JsonArray rows = response != null && response.has("networks")
                && response.get("networks").isJsonArray() ? response.getAsJsonArray("networks") : new JsonArray();
        StringBuilder out = new StringBuilder(label).append(" (").append(rows.size()).append("): ");
        for (int i = 0; i < rows.size(); i++) {
            JsonElement item = rows.get(i);
            if (item.isJsonObject() && item.getAsJsonObject().has("ssid")) {
                if (i > 0) out.append(", ");
                out.append(item.getAsJsonObject().get("ssid").getAsString());
            }
        }
        if (rows.size() == 0) out.append(response != null && response.has("message")
                ? response.get("message").getAsString() : "нет данных");
        return out.toString();
    }

    private void showWifiMappings() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(8), dp(8), dp(8), dp(8));
        TextView info = new TextView(this);
        info.setText("Эти привязки используются голосовым подключением RE:Vision. Разрешены только SSID из доверенного списка.");
        info.setTextColor(Color.WHITE);
        panel.addView(info);
        Button add = new Button(this);
        styleButton(add);
        add.setText("Добавить привязку");
        add.setOnClickListener(v -> editWifiMapping(null));
        panel.addView(add);
        if (wifiMappings.size() == 0) {
            TextView empty = new TextView(this);
            empty.setText("Привязок пока нет.");
            empty.setTextColor(Color.WHITE);
            panel.addView(empty);
        }
        for (JsonElement element : wifiMappings) {
            if (!element.isJsonObject()) continue;
            JsonObject row = element.getAsJsonObject();
            TextView label = new TextView(this);
            label.setText(value(row, "commandName") + " → " + value(row, "ssid")
                    + (row.has("phrases") ? "\\nВарианты: " + row.getAsJsonArray("phrases") : ""));
            label.setTextColor(Color.WHITE);
            panel.addView(label);
            LinearLayout actions = new LinearLayout(this);
            actions.setOrientation(LinearLayout.HORIZONTAL);
            Button edit = new Button(this); styleButton(edit); edit.setText("Изменить");
            edit.setOnClickListener(v -> editWifiMapping(row.deepCopy()));
            Button remove = new Button(this); styleButton(remove); remove.setText("Удалить");
            remove.setOnClickListener(v -> deleteWifiMapping(row));
            actions.addView(edit, new LinearLayout.LayoutParams(0, -2, 1));
            actions.addView(remove, new LinearLayout.LayoutParams(0, -2, 1));
            panel.addView(actions);
        }
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Имена команд Wi-Fi")
                .setView(panel).setPositiveButton("Закрыть", null).create();
        dialog.setOnShowListener(v -> styleDialog(dialog));
        dialog.show();
    }

    private void editWifiMapping(@Nullable JsonObject existing) {
        if (trustedSsids.isEmpty()) {
            status.setText("В RE:Vision нет доступных доверенных SSID. Добавь сети в RE:Vision → Доверенные сети.");
            return;
        }
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(8), dp(8), dp(8), dp(8));
        Spinner ssid = new Spinner(this);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, trustedSsids);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        ssid.setAdapter(adapter);
        EditText commandName = field("Основное имя команды", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        EditText phrases = field("Варианты произношения — по одному на строку", InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        phrases.setMinLines(3);
        form.addView(ssid); form.addView(commandName); form.addView(phrases);
        if (existing != null) {
            int selected = trustedSsids.indexOf(value(existing, "ssid"));
            if (selected >= 0) ssid.setSelection(selected);
            commandName.setText(value(existing, "commandName"));
            if (existing.has("phrases") && existing.get("phrases").isJsonArray()) {
                StringBuilder text = new StringBuilder();
                for (JsonElement item : existing.getAsJsonArray("phrases")) {
                    if (text.length() > 0) text.append("\n");
                    text.append(item.getAsString());
                }
                phrases.setText(text.toString());
            }
        }
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(existing == null ? "Новая привязка Wi-Fi" : "Изменить привязку")
                .setView(form).setNegativeButton("Отмена", null).setPositiveButton("Сохранить", null).create();
        dialog.setOnShowListener(v -> {
            styleDialog(dialog);
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(button -> {
                String alias = commandName.getText().toString().trim();
                if (alias.isEmpty()) { status.setText("Введи основное имя команды."); return; }
                JsonArray updated = new JsonArray();
                String editId = existing == null ? "" : value(existing, "id");
                for (JsonElement item : wifiMappings) {
                    if (!item.isJsonObject() || !value(item.getAsJsonObject(), "id").equals(editId)) updated.add(item.deepCopy());
                }
                JsonArray variants = new JsonArray();
                java.util.HashSet<String> own = new java.util.HashSet<>();
                own.add(normalize(alias));
                for (String line : phrases.getText().toString().split("[\\r\\n,;]+")) {
                    String phrase = line.trim();
                    if (!phrase.isEmpty() && own.add(normalize(phrase))) variants.add(phrase);
                }
                java.util.ArrayList<String> aliasesToCheck = new java.util.ArrayList<>();
                aliasesToCheck.add(alias);
                for (String line : phrases.getText().toString().split("[\\r\\n,;]+")) {
                    String phrase = line.trim();
                    if (phrase.isEmpty()) continue;
                    if (!own.add(normalize(phrase))) {
                        status.setText("Фраза «" + phrase + "» повторяется внутри привязки для сети «"
                                + String.valueOf(ssid.getSelectedItem()) + "». Удали повтор.");
                        return;
                    }
                    variants.add(phrase);
                    aliasesToCheck.add(phrase);
                }
                for (JsonElement item : updated) {
                    JsonObject row = item.getAsJsonObject();
                    java.util.ArrayList<String> existingAliases = new java.util.ArrayList<>();
                    existingAliases.add(value(row, "commandName"));
                    if (row.has("phrases") && row.get("phrases").isJsonArray())
                        for (JsonElement phrase : row.getAsJsonArray("phrases"))
                            existingAliases.add(phrase.getAsString());
                    for (String candidate : existingAliases) {
                        for (String proposed : aliasesToCheck) {
                            if (!normalize(proposed).isEmpty()
                                    && normalize(proposed).equals(normalize(candidate))) {
                                status.setText("Фраза «" + proposed + "» для сети «"
                                        + String.valueOf(ssid.getSelectedItem()) + "» уже используется для сети «"
                                        + value(row, "ssid") + "» (совпадающий вариант: «" + candidate + "»).");
                                return;
                            }
                        }
                    }
                }
                JsonObject next = new JsonObject();
                next.addProperty("id", existing == null ? java.util.UUID.randomUUID().toString() : editId);
                next.addProperty("ssid", String.valueOf(ssid.getSelectedItem()));
                next.addProperty("commandName", alias);
                next.add("phrases", variants);
                updated.add(next);
                dialog.dismiss();
                saveWifiMappings(updated);
            });
        });
        dialog.show();
    }

    private void deleteWifiMapping(JsonObject target) {
        new AlertDialog.Builder(this).setTitle("Удалить привязку?")
                .setMessage("Удалится только голосовое имя. Сохранённая Wi-Fi сеть останется без изменений.")
                .setNegativeButton("Отмена", null).setPositiveButton("Удалить", (d, w) -> {
                    JsonArray updated = new JsonArray();
                    for (JsonElement item : wifiMappings)
                        if (!item.isJsonObject() || !value(item.getAsJsonObject(), "id").equals(value(target, "id")))
                            updated.add(item.deepCopy());
                    saveWifiMappings(updated);
                }).show();
    }

    private void saveWifiMappings(JsonArray updated) {
        status.setText("Сохраняю общие имена Wi-Fi…");
        io.execute(() -> {
            try {
                JsonObject payload = new JsonObject(); payload.add("mappings", updated);
                JsonObject saved = RegistryClient.writeWifiCommandNamesLocal(CommandManagerActivity.this, payload.toString());
                if (!saved.has("ok") || !saved.get("ok").getAsBoolean())
                    throw new IllegalArgumentException(formatWifiNamesError(saved));
                runOnUiThread(() -> {
                    wifiMappings = saved.has("mappings") ? saved.getAsJsonArray("mappings") : updated;
                    status.setText("Имена Wi-Fi сохранены. Голосовой агент использует этот же список.");
                });
            } catch (Exception e) {
                runOnUiThread(() -> status.setText("Ошибка сохранения имён Wi-Fi: " + safeMessage(e)));
            }
        });
    }

    private void renderCommands() {
        list.removeAllViews();
        JsonArray commands = registry.has("commands") ? registry.getAsJsonArray("commands") : new JsonArray();
        if (commands.size() == 0) {
            TextView empty = new TextView(this);
            empty.setText("Каталог пока пуст. Добавь первую запись или импортируй общий JSON-каталог.");
            empty.setTextColor(Color.WHITE);
            empty.setPadding(0, dp(18), 0, dp(18));
            list.addView(empty);
            return;
        }
        for (int i = 0; i < commands.size(); i++) {
            JsonObject item = commands.get(i).getAsJsonObject();
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(dp(8), dp(6), dp(8), dp(6));
            GradientDrawable cardBackground = new GradientDrawable();
            cardBackground.setColor(0xFF111111);
            cardBackground.setCornerRadius(dp(10));
            cardBackground.setStroke(dp(1), 0xFF555555);
            card.setBackground(cardBackground);

            TextView title = new TextView(this);
            title.setText(item.has("name") ? item.get("name").getAsString() : "(без названия)");
            title.setTextColor(Color.WHITE);
            title.setTextSize(16);
            title.setTypeface(null, android.graphics.Typeface.BOLD);
            card.addView(title);

            TextView details = new TextView(this);
            String action = item.has("actionId") ? item.get("actionId").getAsString() : "";
            String phrases = item.has("phrases") ? item.getAsJsonArray("phrases").toString() : "[]";
            String ssid = item.has("ssid") ? item.get("ssid").getAsString() : "";
            details.setText("Действие: " + action + (ssid.isEmpty() ? "" : "\nSSID: " + ssid)
                    + "\nФразы: " + phrases
                    + "\nСостояние: " + (item.has("enabled") && !item.get("enabled").getAsBoolean()
                    ? "выключена" : "включена"));
            details.setTextColor(0xFFE0E0E0);
            details.setTextSize(12);
            card.addView(details);

            LinearLayout buttons = new LinearLayout(this);
            buttons.setOrientation(LinearLayout.HORIZONTAL);
            Button edit = new Button(this);
            styleCompactCommandButton(edit);
            edit.setText("Изменить");
            edit.setOnClickListener(v -> editCommand(item.deepCopy()));
            Button delete = new Button(this);
            styleCompactCommandButton(delete);
            delete.setText("Удалить");
            delete.setOnClickListener(v -> confirmDelete(item));
            buttons.addView(edit, new LinearLayout.LayoutParams(0, dp(34), 1));
            buttons.addView(delete, new LinearLayout.LayoutParams(0, dp(34), 1));
            card.addView(buttons);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.bottomMargin = dp(6);
            list.addView(card, lp);
        }
    }

    private void editCommand(@Nullable JsonObject existing) {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(8);
        form.setPadding(pad, pad, pad, pad);

        EditText name = field("Название команды", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        EditText action = field("Action ID (например, wifi_connect)", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        EditText ssid = field("SSID (необязательно)", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        EditText deviceName = field("Имя компьютера/устройства (необязательно)", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        EditText phrases = field("Фразы и варианты произношения — каждая с новой строки",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        phrases.setMinLines(3);
        EditText params = field("Параметры действия в JSON (необязательно)", InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        params.setMinLines(2);
        CheckBox enabled = new CheckBox(this);
        enabled.setText("Команда включена");
        enabled.setTextColor(Color.WHITE);
        enabled.setButtonTintList(ColorStateList.valueOf(Color.WHITE));
        enabled.setChecked(true);
        form.addView(name); form.addView(action); form.addView(ssid); form.addView(deviceName);
        form.addView(phrases); form.addView(params); form.addView(enabled);

        if (existing != null) {
            name.setText(value(existing, "name"));
            action.setText(value(existing, "actionId"));
            ssid.setText(value(existing, "ssid"));
            deviceName.setText(value(existing, "deviceName"));
            if (existing.has("params") && existing.get("params").isJsonObject())
                params.setText(existing.getAsJsonObject("params").toString());
            if (existing.has("enabled")) enabled.setChecked(existing.get("enabled").getAsBoolean());
            if (existing.has("phrases") && existing.get("phrases").isJsonArray()) {
                StringBuilder p = new StringBuilder();
                for (JsonElement phrase : existing.getAsJsonArray("phrases")) {
                    if (p.length() > 0) p.append("\n");
                    p.append(phrase.getAsString());
                }
                phrases.setText(p.toString());
            }
        }

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(existing == null ? "Новая команда" : "Редактирование команды")
                .setView(form)
                .setNegativeButton("Отмена", null)
                .setPositiveButton("Сохранить", null)
                .create();
        dialog.setOnShowListener(v -> {
            styleDialog(dialog);
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(button -> {
            String commandName = name.getText().toString().trim();
            String actionId = action.getText().toString().trim();
            String network = ssid.getText().toString().trim();
            String targetDevice = deviceName.getText().toString().trim();
            JsonObject actionParams;
            try {
                JsonElement parsedParams = JsonParser.parseString(params.getText().toString().trim().isEmpty()
                        ? "{}" : params.getText().toString().trim());
                if (!parsedParams.isJsonObject()) throw new IllegalArgumentException("Параметры должны быть JSON-объектом.");
                actionParams = parsedParams.getAsJsonObject();
            } catch (Exception invalidParams) {
                status.setText("Проверь JSON параметров: " + safeMessage(invalidParams));
                return;
            }
            if (commandName.isEmpty() || actionId.isEmpty()) {
                status.setText("Название и Action ID обязательны.");
                return;
            }
            JsonArray aliases = new JsonArray();
            java.util.HashSet<String> unique = new java.util.HashSet<>();
            for (String phrase : phrases.getText().toString().split("[\\r\\n,;]+")) {
                String trimmed = phrase.trim();
                String key = normalize(trimmed);
                if (!trimmed.isEmpty() && unique.add(key)) aliases.add(trimmed);
            }
            if (!validateNoConflicts(existing, commandName, aliases)) return;

            JsonObject item = existing == null ? new JsonObject() : existing.deepCopy();
            if (!item.has("id")) item.addProperty("id", java.util.UUID.randomUUID().toString());
            item.addProperty("name", commandName);
            item.addProperty("actionId", actionId);
            item.add("phrases", aliases);
            if (network.isEmpty()) item.remove("ssid"); else item.addProperty("ssid", network);
            if (targetDevice.isEmpty()) item.remove("deviceName"); else item.addProperty("deviceName", targetDevice);
            item.add("params", actionParams);
            item.addProperty("enabled", enabled.isChecked());
            JsonArray rows = registry.has("commands") ? registry.getAsJsonArray("commands") : new JsonArray();
            JsonArray updated = new JsonArray();
            String editingId = item.get("id").getAsString();
            for (JsonElement row : rows) {
                if (!row.isJsonObject() || !editingId.equals(value(row.getAsJsonObject(), "id"))) updated.add(row.deepCopy());
            }
            updated.add(item);
            registry.add("commands", updated);
            dialog.dismiss();
            saveRegistry();
            });
        });
        dialog.show();
    }

    private boolean validateNoConflicts(@Nullable JsonObject existing, String name, JsonArray phrases) {
        java.util.HashSet<String> own = new java.util.HashSet<>();
        own.add(normalize(name));
        for (JsonElement phrase : phrases) own.add(normalize(phrase.getAsString()));
        String currentId = existing == null ? "" : value(existing, "id");
        JsonArray rows = registry.getAsJsonArray("commands");
        for (JsonElement element : rows) {
            if (!element.isJsonObject()) continue;
            JsonObject row = element.getAsJsonObject();
            if (currentId.equals(value(row, "id"))) continue;
            java.util.ArrayList<String> candidates = new java.util.ArrayList<>();
            candidates.add(value(row, "name"));
            if (row.has("phrases") && row.get("phrases").isJsonArray()) {
                for (JsonElement phrase : row.getAsJsonArray("phrases")) candidates.add(phrase.getAsString());
            }
            for (String candidate : candidates) if (own.contains(normalize(candidate))) {
                status.setText("Конфликт фраз с командой «" + value(row, "name") + "». Измени фразу, чтобы избежать неоднозначности.");
                return false;
            }
        }
        return true;
    }

    private void confirmDelete(JsonObject item) {
        AlertDialog deleteDialog = new AlertDialog.Builder(this)
                .setTitle("Удалить команду?")
                .setMessage("Будет удалена только запись «" + value(item, "name") + "». Устройство и Wi-Fi сеть не затрагиваются.")
                .setNegativeButton("Отмена", null)
                .setPositiveButton("Удалить", (d, w) -> {
                    JsonArray updated = new JsonArray();
                    for (JsonElement row : registry.getAsJsonArray("commands")) {
                        if (!row.isJsonObject() || !value(row.getAsJsonObject(), "id").equals(value(item, "id")))
                            updated.add(row.deepCopy());
                    }
                    registry.add("commands", updated);
                    saveRegistry();
                }).create();
        deleteDialog.setOnShowListener(v -> styleDialog(deleteDialog));
        deleteDialog.show();
    }

    private void saveRegistry() {
        status.setText("Сохраняю каталог…");
        JsonObject outgoing = registry.deepCopy();
        outgoing.remove("ok");
        io.execute(() -> {
            try {
                JsonObject saved = RegistryClient.writeCommandRegistryLocal(
                        CommandManagerActivity.this, outgoing.toString());
                if (!saved.has("ok") || !saved.get("ok").getAsBoolean())
                    throw new IllegalArgumentException(saved.has("error") ? saved.get("error").getAsString() : "Не удалось сохранить каталог");
                runOnUiThread(() -> {
                    registry = saved;
                    registry.remove("ok");
                    status.setText("Сохранено. Записей: " + registry.getAsJsonArray("commands").size()
                            + ", ревизия: " + registry.get("revision").getAsLong());
                    renderCommands();
                });
            } catch (Exception e) {
                runOnUiThread(() -> status.setText("Ошибка сохранения: " + safeMessage(e)
                        + ". Изменения оставлены на экране; повтори сохранение после восстановления связи."));
            }
        });
    }

    private EditText field(String hint, int inputType) {
        EditText edit = new EditText(this);
        edit.setHint(hint);
        edit.setTextColor(Color.WHITE);
        edit.setHintTextColor(0xFFAAAAAA);
        edit.setBackgroundTintList(ColorStateList.valueOf(0xFFAAAAAA));
        edit.setInputType(inputType);
        edit.setSingleLine(false);
        edit.setTextSize(16);
        return edit;
    }

    private void styleButton(Button button) {
        button.setTextColor(Color.WHITE);
        button.setBackgroundTintList(ColorStateList.valueOf(0xFF242424));
    }

    private void styleCompactCommandButton(Button button) {
        styleButton(button);
        button.setTextSize(12);
        button.setAllCaps(false);
        button.setMinHeight(dp(34));
        button.setMinimumHeight(dp(34));
        button.setPadding(dp(4), 0, dp(4), 0);
    }

    private String formatWifiNamesError(JsonObject response) {
        if (response == null) return "RE:Vision не вернул подробности ошибки.";
        String message = value(response, "message");
        if (!message.isEmpty()) return message;

        String code = value(response, "error");
        if ("wifi_command_phrase_conflict".equals(code)) {
            String phrase = value(response, "conflictingPhrase");
            String currentSsid = value(response, "currentSsid");
            String existingSsid = value(response, "existingSsid");
            String existingPhrase = value(response, "existingPhrase");
            if (!phrase.isEmpty() && !existingSsid.isEmpty()) {
                return "Фраза «" + phrase + "» для сети «" + currentSsid
                        + "» уже используется для сети «" + existingSsid + "»"
                        + (existingPhrase.isEmpty() ? "." : " (совпавший вариант: «" + existingPhrase + "»).");
            }
            return "Одна из фраз уже используется в другой Wi-Fi привязке. Проверь основные имена и варианты произношения.";
        }
        if ("wifi_command_phrase_invalid".equals(code))
            return "Одна из фраз не содержит букв или цифр. Укажи произносимое имя или вариант.";
        if ("wifi_command_names_write_failed".equals(code))
            return "RE:Vision не смог записать список имён Wi-Fi. Повтори попытку.";
        return code.isEmpty() ? "Не удалось сохранить привязки." : "Код ошибки: " + code;
    }

    private void styleDialog(AlertDialog dialog) {
        if (dialog.getWindow() != null) dialog.getWindow().setBackgroundDrawable(
                new android.graphics.drawable.ColorDrawable(Color.BLACK));
        int titleId = getResources().getIdentifier("alertTitle", "id", "android");
        if (titleId != 0) {
            TextView title = dialog.findViewById(titleId);
            if (title != null) title.setTextColor(Color.WHITE);
        }
        Button positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        Button negative = dialog.getButton(AlertDialog.BUTTON_NEGATIVE);
        if (positive != null) styleButton(positive);
        if (negative != null) styleButton(negative);
        android.widget.TextView message = dialog.findViewById(android.R.id.message);
        if (message != null) message.setTextColor(Color.WHITE);
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim().replace('ё', 'е').toLowerCase(Locale.ROOT)
                .replaceAll("[^\\p{L}\\p{N}]", "");
    }

    private static String value(JsonObject object, String key) {
        return object != null && object.has(key) && !object.get(key).isJsonNull()
                ? object.get(key).getAsString() : "";
    }

    private static String safeMessage(Exception e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    @Override protected void onDestroy() {
        io.shutdownNow();
        super.onDestroy();
    }
}

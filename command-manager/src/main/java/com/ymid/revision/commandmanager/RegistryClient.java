package com.ymid.revision.commandmanager;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;
import android.os.Bundle;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

final class RegistryClient {
    private static final Uri URI = Uri.parse("content://com.ymid.wakeonlan.commandregistry");
    private RegistryClient() {}

    private static JsonObject invoke(Context context, String method, String json) {
        Bundle extras = new Bundle();
        if (json != null) extras.putString("json", json);
        Bundle result = context.getContentResolver().call(URI, method, null, extras);
        if (result == null || result.getString("json") == null)
            throw new IllegalStateException("RE:Vision не ответил. Проверь, установлена ли RE:Vision и совпадает ли подпись приложений.");
        return JsonParser.parseString(result.getString("json")).getAsJsonObject();
    }

    static JsonObject readCommandRegistryLocal(Context context) { return invoke(context, "read_registry", null); }
    static JsonObject writeCommandRegistryLocal(Context context, String raw) { return invoke(context, "write_registry", raw); }
    static JsonObject trustedWifiNetworksLocal(Context context) { return invoke(context, "trusted_wifi", null); }
    static JsonObject wifiNetworksLocal(Context context) { return invoke(context, "visible_wifi", null); }
    static JsonObject readWifiCommandNamesLocal(Context context) { return invoke(context, "read_wifi_command_names", null); }
    static JsonObject writeWifiCommandNamesLocal(Context context, String raw) { return invoke(context, "write_wifi_command_names", raw); }
}

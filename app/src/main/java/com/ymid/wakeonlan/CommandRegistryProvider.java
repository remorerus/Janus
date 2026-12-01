package com.ymid.wakeonlan;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;

import com.google.gson.JsonObject;
import com.ymid.wakeonlan.voice.VoiceBridgeAccessibilityService;

/**
 * Narrow, signature-permission protected bridge for the standalone Command Manager.
 * Exposes registry metadata and read-only SSID lists only; it cannot execute actions.
 */
public final class CommandRegistryProvider extends ContentProvider {
    public static final String AUTHORITY = "com.ymid.wakeonlan.commandregistry";
    public static final String PERMISSION = "com.ymid.wakeonlan.permission.MANAGE_COMMAND_REGISTRY";

    @Override public boolean onCreate() { return getContext() != null; }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        getContext().enforceCallingPermission(PERMISSION, "Command Manager signature permission required");
        Bundle result = new Bundle();
        if ("read_registry".equals(method)) {
            result.putString("json", VoiceBridgeAccessibilityService.readCommandRegistryLocal(getContext()).toString());
        } else if ("write_registry".equals(method)) {
            String raw = extras == null ? null : extras.getString("json");
            JsonObject response = raw == null ? error("missing_registry") :
                    VoiceBridgeAccessibilityService.writeCommandRegistryLocal(getContext(), raw);
            result.putString("json", response.toString());
        } else if ("trusted_wifi".equals(method)) {
            result.putString("json", VoiceBridgeAccessibilityService.trustedWifiNetworksLocal(getContext()).toString());
        } else if ("read_wifi_command_names".equals(method)) {
            result.putString("json", VoiceBridgeAccessibilityService.readWifiCommandNamesLocal(getContext()).toString());
        } else if ("write_wifi_command_names".equals(method)) {
            String raw = extras == null ? null : extras.getString("json");
            JsonObject response = raw == null ? error("missing_wifi_command_names") :
                    VoiceBridgeAccessibilityService.writeWifiCommandNamesLocal(getContext(), raw);
            result.putString("json", response.toString());
        } else if ("visible_wifi".equals(method)) {
            result.putString("json", VoiceBridgeAccessibilityService.wifiNetworksLocal(getContext()).toString());
        } else {
            result.putString("json", error("unsupported_method").toString());
        }
        return result;
    }

    private static JsonObject error(String value) {
        JsonObject out = new JsonObject(); out.addProperty("error", value); return out;
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) { return null; }
    @Override public String getType(Uri uri) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { throw new UnsupportedOperationException(); }
}

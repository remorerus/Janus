package com.ymid.wakeonlan;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Process;
import android.util.Log;
import com.ymid.wakeonlan.monitoring.DeviceMirrorBackgroundMonitor;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * Lightweight entry point. The SQLCipher/Room implementation is resolved by
 * reflection only after Android has published this ContentProvider.
 */
public final class DeviceMirrorProvider extends ContentProvider {
    private static final String TAG = "RevisionDeviceMirror";
    public static final String AUTHORITY = "com.ymid.wakeonlan.devicemirror";
    public static final String PERMISSION = "com.ymid.wakeonlan.permission.READ_DEVICE_MIRROR";
    public static final Uri DEVICES_URI = Uri.parse("content://" + AUTHORITY + "/devices");

    private volatile Object reader;
    private volatile java.lang.reflect.Method readerCall;

    @Override public boolean onCreate() {
        Log.i(TAG, "PROVIDER_ONCREATE_BEGIN pid=" + Process.myPid()
                + " context=" + (getContext() != null));
        boolean ready = getContext() != null;
        Log.i(TAG, "PROVIDER_ONCREATE_END pid=" + Process.myPid() + " ready=" + ready);
        return ready;
    }

    @Override public Bundle call(@NonNull String methodName, @Nullable String arg, @Nullable Bundle extras) {
        Log.i(TAG, "PROVIDER_CALL_BEGIN pid=" + Process.myPid() + " method=" + methodName);
        Context context = getContext();
        if (context == null) {
            Bundle result = new Bundle();
            result.putString("error", "provider_unavailable");
            return result;
        }
        context.enforceCallingPermission(PERMISSION, "Janus device mirror permission required");

        if ("set_widget_monitoring".equals(methodName)) {
            boolean enabled = extras != null && extras.getBoolean("enabled", false);
            boolean saved = context.getSharedPreferences("revision_widget_mode", Context.MODE_PRIVATE)
                    .edit().putBoolean("enabled", enabled).commit();
            if (enabled) {
                DeviceMirrorBackgroundMonitor.start(context);
            } else {
                DeviceMirrorBackgroundMonitor.stop(context);
                Object existingReader = reader;
                if (existingReader != null) {
                    try {
                        java.lang.reflect.Method stopObservers =
                                existingReader.getClass().getDeclaredMethod("stopObservers");
                        stopObservers.setAccessible(true);
                        stopObservers.invoke(existingReader);
                    } catch (Throwable failure) {
                        Log.w(TAG, "Could not detach snapshot observers", failure);
                    }
                }
            }
            Bundle result = new Bundle();
            result.putBoolean("ok", saved);
            result.putBoolean("enabled", enabled);
            return result;
        }

        if ("read_devices_snapshot".equals(methodName)
                && !context.getSharedPreferences("revision_widget_mode", Context.MODE_PRIVATE)
                        .getBoolean("enabled", false)) {
            Bundle result = new Bundle();
            result.putString("error", "widget_mode_off");
            return result;
        }

        try {
            Object current = reader;
            java.lang.reflect.Method callMethod = readerCall;
            if (current == null || callMethod == null) {
                synchronized (this) {
                    current = reader;
                    callMethod = readerCall;
                    if (current == null || callMethod == null) {
                        // Do not resolve the implementation class until publication
                        // has completed and a client actually requests mirror data.
                        Class<?> implementation = Class.forName(
                                "com.ymid.wakeonlan.DeviceMirrorSnapshotReader");
                        java.lang.reflect.Constructor<?> constructor =
                                implementation.getDeclaredConstructor(Context.class);
                        constructor.setAccessible(true);
                        current = constructor.newInstance(context);
                        callMethod = implementation.getDeclaredMethod("call",
                                Context.class, String.class, String.class, Bundle.class);
                        callMethod.setAccessible(true);
                        reader = current;
                        readerCall = callMethod;
                    }
                }
            }
            Bundle result = (Bundle) callMethod.invoke(current, context, methodName, arg, extras);
            Log.i(TAG, "PROVIDER_CALL_END pid=" + Process.myPid() + " method=" + methodName
                    + " hasJson=" + (result != null && result.containsKey("json")));
            return result;
        } catch (Throwable failure) {
            Bundle result = new Bundle();
            Throwable cause = failure instanceof java.lang.reflect.InvocationTargetException
                    && failure.getCause() != null ? failure.getCause() : failure;
            Log.e(TAG, "PROVIDER_CALL_FAILURE pid=" + Process.myPid() + " method=" + methodName, cause);
            result.putString("error", "provider_initialization_failed");
            result.putString("detail", cause.getClass().getSimpleName());
            return result;
        }
    }

    @Nullable @Override public Cursor query(@NonNull Uri uri, @Nullable String[] projection,
            @Nullable String selection, @Nullable String[] selectionArgs, @Nullable String sortOrder) {
        throw new UnsupportedOperationException("Use read_devices_snapshot");
    }

    @Nullable @Override public String getType(@NonNull Uri uri) { return null; }

    @Nullable @Override public Uri insert(@NonNull Uri uri, @Nullable ContentValues values) {
        throw new UnsupportedOperationException("Read only");
    }

    @Override public int delete(@NonNull Uri uri, @Nullable String selection, @Nullable String[] selectionArgs) {
        throw new UnsupportedOperationException("Read only");
    }

    @Override public int update(@NonNull Uri uri, @Nullable ContentValues values,
            @Nullable String selection, @Nullable String[] selectionArgs) {
        throw new UnsupportedOperationException("Read only");
    }
}

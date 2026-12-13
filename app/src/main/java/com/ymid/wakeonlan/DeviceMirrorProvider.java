package com.ymid.wakeonlan;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/** Lightweight ContentProvider entry point; database code is loaded on first call. */
public final class DeviceMirrorProvider extends ContentProvider {
    public static final String AUTHORITY = "com.ymid.wakeonlan.devicemirror";
    public static final String PERMISSION = "com.ymid.wakeonlan.permission.READ_DEVICE_MIRROR";
    public static final Uri DEVICES_URI = Uri.parse("content://" + AUTHORITY + "/devices");
    private volatile Object reader;
    private volatile java.lang.reflect.Method readerCall;

    @Override public boolean onCreate() {
        return getContext() != null;
    }

    @Override public Bundle call(@NonNull String methodNameValue, @Nullable String arg, @Nullable Bundle extras) {
        Context context = getContext();
        if (context == null) {
            Bundle result = new Bundle();
            result.putString("error", "provider_unavailable");
            return result;
        }
        context.enforceCallingPermission(PERMISSION, "Janus device mirror permission req        try {
            Object current = reader;
            java.lang.reflect.Method method = readerCall;
            if (current == null || method == null) {
                synchronized (this) {
                    current = reader;
                    method = readerCall;
                    if (current == null || method == null) {
                        // Resolve the implementation by name only after Android has
                        // published this lightweight ContentProvider.
                        Class<?> implementation = Class.forName(
                                "com.ymid.wakeonlan.DeviceMirrorSnapshotReader");
                        java.lang.reflect.Constructor<?> constructor =
                                implementation.getDeclaredConstructor(Context.class);
                        constructor.setAccessible(true);
                        current = constructor.newInstance(context);
                        method = implementation.getDeclaredMethod("call",
                                Context.class, String.class, String.class, Bundle.class);
                        method.setAccessible(true);
                        reader = current;
                        readerCall = method;
                    }
                }
            }
            return (Bundle) method.invoke(current, context, methodNameValue, arg, extras);
        } catch (Throwable failure) {
            Bundle result = new Bundle();
            Throwable cause = failure instanceof java.lang.reflect.InvocationTargetException
                    && failure.getCause() != null ? failure.getCause() : failure;
            result.putString("error", "provider_initialization_failed");
            result.putString("detail", cause.getClass().getSimpleName());
            return result;
        } extras);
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

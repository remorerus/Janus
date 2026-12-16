package com.ymid.wakeonlan;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Process;
import android.os.IBinder;
import android.os.RemoteException;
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
    private volatile IBinder widgetOwnerLease;
    private volatile IBinder.DeathRecipient widgetOwnerDeathRecipient;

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
        // This provider and MirrorConnectorService share :device_mirror. For an in-process
// ContentProvider.call(), enforceCallingPermission() rejects the self-call because
// there is no external Binder caller. Keep the permission check, including the
// caller-or-self path, while allowing the app's own same-process runtime.
        context.enforceCallingOrSelfPermission(PERMISSION, "Janus device mirror permission required");

        if ("update_device_order".equals(methodName)) {
            String order = extras == null ? null : extras.getString("device_ids", "");
            if (order == null) order = "";
            // SharedPreferences are cached per process. DeviceListFragment runs in the
            // main process while this provider runs in :device_mirror, so the main-process
            // write is invisible here until the order is explicitly delivered over Binder.
            boolean saved = context.getSharedPreferences("revision_device_order", Context.MODE_PRIVATE)
                    .edit().putString("device_ids", order).commit();
            Bundle result = new Bundle();
            result.putBoolean("ok", saved);
            result.putString("device_ids", order);
            Log.i(TAG, "DEVICE_ORDER_UPDATED pid=" + Process.myPid()
                    + " saved=" + saved + " ids=" + order);
            return result;
        }

        if ("get_widget_monitoring".equals(methodName)) {
            Bundle result = new Bundle();
            result.putBoolean("ok", true);
            result.putBoolean("enabled", isWidgetModeEnabled(context));
            return result;
        }

        if ("set_widget_monitoring".equals(methodName)) {
            boolean enabled = extras != null && extras.getBoolean("enabled", false);
            synchronized (this) {
                if (enabled) {
                    IBinder owner = extras == null ? null : extras.getBinder("owner");
                    if (owner == null) return widgetModeError("widget_owner_lease_required");
                    unlinkWidgetOwnerLocked();
                    IBinder.DeathRecipient death = () -> stopWidgetMonitoringAfterOwnerDeath(context, owner);
                    try {
                        owner.linkToDeath(death, 0);
                    } catch (RemoteException alreadyDead) {
                        return widgetModeError("widget_owner_already_dead");
                    }
                    widgetOwnerLease = owner;
                    widgetOwnerDeathRecipient = death;
                    boolean saved = context.getSharedPreferences("revision_widget_mode", Context.MODE_PRIVATE)
                            .edit().putBoolean("enabled", true).commit();
                    if (!saved) {
                        unlinkWidgetOwnerLocked();
                        return widgetModeError("widget_mode_persist_failed");
                    }
                    DeviceMirrorBackgroundMonitor.start(context);
                    Bundle result = new Bundle();
                    result.putBoolean("ok", true);
                    result.putBoolean("enabled", true);
                    return result;
                }

                unlinkWidgetOwnerLocked();
                boolean saved = context.getSharedPreferences("revision_widget_mode", Context.MODE_PRIVATE)
                        .edit().putBoolean("enabled", false).commit();
                DeviceMirrorBackgroundMonitor.stop(context);
                detachSnapshotObservers();
                Bundle result = new Bundle();
                result.putBoolean("ok", saved);
                result.putBoolean("enabled", false);
                return result;
            }
        }

        if ("read_devices_snapshot".equals(methodName) && !isWidgetModeEnabled(context)) {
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

    private boolean isWidgetModeEnabled(Context context) {
        synchronized (this) {
            android.content.SharedPreferences prefs = context.getSharedPreferences(
                    "revision_widget_mode", Context.MODE_PRIVATE);
            if (prefs.getBoolean("enabled", false)
                    && (widgetOwnerLease == null || !widgetOwnerLease.isBinderAlive())) {
                unlinkWidgetOwnerLocked();
                prefs.edit().putBoolean("enabled", false).commit();
                DeviceMirrorBackgroundMonitor.stop(context);
                detachSnapshotObservers();
                Log.w(TAG, "Stale widget mode found without a live RE:Vision runtime owner; forced OFF");
            }
            return prefs.getBoolean("enabled", false);
        }
    }

    private Bundle widgetModeError(String code) {
        Bundle result = new Bundle();
        result.putBoolean("ok", false);
        result.putString("error", code);
        return result;
    }

    private void unlinkWidgetOwnerLocked() {
        IBinder owner = widgetOwnerLease;
        IBinder.DeathRecipient death = widgetOwnerDeathRecipient;
        widgetOwnerLease = null;
        widgetOwnerDeathRecipient = null;
        if (owner != null && death != null) {
            try { owner.unlinkToDeath(death, 0); } catch (RuntimeException ignored) { }
        }
    }

    private void stopWidgetMonitoringAfterOwnerDeath(Context context, IBinder deadOwner) {
        synchronized (this) {
            if (widgetOwnerLease != deadOwner) return;
            widgetOwnerLease = null;
            widgetOwnerDeathRecipient = null;
            context.getSharedPreferences("revision_widget_mode", Context.MODE_PRIVATE)
                    .edit().putBoolean("enabled", false).commit();
            DeviceMirrorBackgroundMonitor.stop(context);
            detachSnapshotObservers();
            Log.w(TAG, "Widget owner process died; mirror monitoring forced OFF");
        }
    }

    private void detachSnapshotObservers() {
        Object existingReader = reader;
        if (existingReader == null) return;
        try {
            java.lang.reflect.Method stopObservers =
                    existingReader.getClass().getDeclaredMethod("stopObservers");
            stopObservers.setAccessible(true);
            stopObservers.invoke(existingReader);
        } catch (Throwable failure) {
            Log.w(TAG, "Could not detach snapshot observers", failure);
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

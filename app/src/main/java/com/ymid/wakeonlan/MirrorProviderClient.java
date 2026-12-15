package com.ymid.wakeonlan;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Bundle;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Sends every Janus ContentProvider operation through a separate process.
 * Android may kill a client process when a cold Provider fails to publish;
 * keeping this boundary outside RevisionWidgetRuntimeService protects the widget servers.
 */
final class MirrorProviderClient implements AutoCloseable {
    static final String ACTION_CALL = "com.ymid.wakeonlan.WIDGET_RUNTIME.MIRROR_PROVIDER_CALL";
    static final String ACTION_RESULT = "com.ymid.wakeonlan.WIDGET_RUNTIME.MIRROR_PROVIDER_RESULT";
    static final String EXTRA_REQUEST_ID = "requestId";
    static final String EXTRA_METHOD = "method";
    static final String EXTRA_ARGUMENT = "argument";
    static final String EXTRA_EXTRAS = "providerExtras";
    static final String EXTRA_RESPONSE = "providerResponse";
    static final String EXTRA_FIRE_AND_FORGET = "fireAndForget";

    private static final class Pending {
        final CountDownLatch latch = new CountDownLatch(1);
        volatile Bundle response;
    }

    private final Context context;
    private final AtomicLong nextId = new AtomicLong();
    private final ConcurrentHashMap<Long, Pending> pending = new ConcurrentHashMap<>();
    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context ignored, Intent intent) {
            long id = intent.getLongExtra(EXTRA_REQUEST_ID, -1L);
            Pending item = pending.remove(id);
            if (item == null) return;
            item.response = intent.getBundleExtra(EXTRA_RESPONSE);
            item.latch.countDown();
        }
    };
    private volatile boolean closed;

    MirrorProviderClient(Context context) {
        this.context = context.getApplicationContext();
        IntentFilter filter = new IntentFilter(ACTION_RESULT);
        if (Build.VERSION.SDK_INT >= 33) {
            this.context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            this.context.registerReceiver(receiver, filter);
        }
    }

    Bundle call(String method, String argument, Bundle extras, long timeoutMs) throws Exception {
        if (closed) throw new IllegalStateException("mirror_client_closed");
        long id = nextId.incrementAndGet();
        Pending item = new Pending();
        pending.put(id, item);
        try {
            startRequest(id, method, argument, extras, false);
            if (!item.latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                throw new java.util.concurrent.TimeoutException("janus_provider_timeout:" + method);
            }
            Bundle response = item.response;
            if (response == null) throw new IllegalStateException("empty_provider_response");
            return response;
        } finally {
            pending.remove(id);
        }
    }

    void sendNoWait(String method, String argument, Bundle extras) {
        if (closed) return;
        startRequest(nextId.incrementAndGet(), method, argument, extras, true);
    }

    private void startRequest(long id, String method, String argument,
            Bundle extras, boolean fireAndForget) {
        Intent request = new Intent(context, MirrorConnectorService.class)
                .setAction(ACTION_CALL)
                .putExtra(EXTRA_REQUEST_ID, id)
                .putExtra(EXTRA_METHOD, method)
                .putExtra(EXTRA_ARGUMENT, argument)
                .putExtra(EXTRA_FIRE_AND_FORGET, fireAndForget);
        if (extras != null) request.putExtra(EXTRA_EXTRAS, extras);
        context.startService(request);
    }

    @Override public void close() {
        closed = true;
        try { context.unregisterReceiver(receiver); } catch (RuntimeException ignored) { }
        for (Pending item : pending.values()) item.latch.countDown();
        pending.clear();
    }
}

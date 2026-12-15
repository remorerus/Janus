package com.remorerus.revisionbridgelab;

import android.app.Service;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Isolated process boundary for Janus ContentProvider calls. A Provider cold-start
 * timeout may terminate this process, but must never terminate LocalBridgeService.
 */
public final class MirrorConnectorService extends Service {
    private final ExecutorService calls = Executors.newCachedThreadPool();
    private final AtomicInteger pendingCalls = new AtomicInteger();
    private volatile int latestStartId;

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || !MirrorProviderClient.ACTION_CALL.equals(intent.getAction())) {
            stopSelfResult(startId);
            return START_NOT_STICKY;
        }
        latestStartId = startId;
        pendingCalls.incrementAndGet();
        final long requestId = intent.getLongExtra(MirrorProviderClient.EXTRA_REQUEST_ID, -1L);
        final String method = intent.getStringExtra(MirrorProviderClient.EXTRA_METHOD);
        final String argument = intent.getStringExtra(MirrorProviderClient.EXTRA_ARGUMENT);
        final Bundle extras = intent.getBundleExtra(MirrorProviderClient.EXTRA_EXTRAS);
        final boolean fireAndForget = intent.getBooleanExtra(
                MirrorProviderClient.EXTRA_FIRE_AND_FORGET, false);

        calls.execute(() -> {
            Bundle response;
            try {
                response = getContentResolver().call(
                        Uri.parse("content://com.ymid.wakeonlan.devicemirror/devices"),
                        method, argument, extras);
                if (response == null) {
                    response = new Bundle();
                    response.putString("error", "empty_provider_response");
                }
            } catch (Throwable failure) {
                response = new Bundle();
                response.putString("error", failure.getClass().getSimpleName()
                        + ":" + String.valueOf(failure.getMessage()));
            }

            if (!fireAndForget) {
                Intent result = new Intent(MirrorProviderClient.ACTION_RESULT)
                        .setPackage(getPackageName())
                        .putExtra(MirrorProviderClient.EXTRA_REQUEST_ID, requestId)
                        .putExtra(MirrorProviderClient.EXTRA_RESPONSE, response);
                sendBroadcast(result);
            }
            if (pendingCalls.decrementAndGet() == 0) stopSelfResult(latestStartId);
        });
        return START_NOT_STICKY;
    }

    @Override public void onDestroy() {
        calls.shutdownNow();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}

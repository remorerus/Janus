# Uploaded Bridge Lab APK baseline verification

This branch is based on the source revision embedded in the uploaded `bridge-lab-release.apk`:
`9f0517851dc5909911b71b6ab34d73d521c67ba7`.

The device mirror path is:

1. Bridge Lab checks `READ_DEVICE_MIRROR`.
2. Bridge Lab calls `content://com.ymid.wakeonlan.devicemirror/devices`.
3. Janus returns a JSON snapshot from its device registry.
4. Bridge Lab stores the snapshot locally and exposes dashboard and ping-history data.

When synchronization fails, `lastSyncError` now contains the failure class and message (bounded to 240 characters), and the monitor retries with bounded backoff from 5 to 60 seconds. The normal 60-second refresh remains enabled.

The instrumentation test `test05BridgeLabReadsJanusDeviceMirrorSnapshot` verifies the signature permission and a real provider call. The dashboard test accepts both a live local snapshot (HTTP 200) and an unavailable local snapshot (HTTP 503); it does not mistake a working provider for a failure.

A successful compile is not sufficient: the provider integration test must pass before runtime connectivity is considered verified.

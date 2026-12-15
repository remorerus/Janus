# CHECKPOINT — RE:Widget unified power mode
Date: 2026-12-15
Repository: remorerus/Janus
Branch: feature/revision-ssh-full-windows-agent-migration-from-141
Base checkpoint: f7ed9c7a8bb27b999aa8fef06a45f7efe5bcb0e4
Implementation head at latest code update: 2b34d36a219b1ddc281089eed5738ca9bf7a1c2c

## Required behavior
- "Ревижн, покажи/включи виджеты" starts the complete widget subsystem: RE:Vision Device Mirror source, Bridge Lab, HTTP/WebSocket listeners, mirror and device monitoring, ping, then widget clients.
- "Ревижн, скрой/убери/закрой/выключи виджеты" stops the complete widget subsystem. The Voice Bridge, Recovery, Windows Agent, SSH Agent, Wi-Fi radio, ordinary device monitoring, and notifications remain independent and available.
- Default mode is OFF after boot. Bridge Lab must not auto-start from boot/package events or merely opening MainActivity.
- Repeated ON/OFF requests must be idempotent and must not duplicate services, executors, observers, timers, or connections.
- Do not change widget positions, sizes, CSS, refresh intervals, or unrelated UI.

## Persistent-widget visibility limitation
Rokid AIUI Persistent Widgets have no documented per-widget hide/show API. The CLI layout clear operation removes all persistent and overlay placements, so it is not safe for voice control. The implementation therefore uses the agreed fallback: Persistent Widgets remain visible, but their sockets close, reconnect loops stop, and all widget-specific polling and services stop. They display an OFFLINE/OFF state when they receive the shutdown event. A later ON command restarts the chain; widget clients make a fresh connection on the next attach.

## Implemented lifecycle
1. Voice agent actions `widgets_enable` / `widgets_disable`; legacy `show_widget` maps to enable. Phrases include "покажи/включи" and "скрой/убери/закрой/выключи виджеты".
2. Voice Bridge exposes authenticated `POST /widgets/mode` on its existing service. It starts/stops the explicit Bridge Lab component and waits for actual readiness/teardown. ON requires HTTP, WebSocket, a live Provider lease, and a fresh RE:Vision mirror snapshot. OFF waits until both Bridge Lab ports 38764 and 38765 are closed.
3. Bridge Lab service is no longer started by boot/package receivers or MainActivity creation. It is `START_NOT_STICKY`; the service runs only in widget mode.
4. The RE:Vision DeviceMirrorProvider runs in `:device_mirror`, has an OFF-by-default mode gate, and only accepts snapshot reads while a live Bridge Lab Binder lease exists. Binder death forces mirror monitoring OFF if Bridge Lab crashes or its process is killed.
5. Room multi-instance invalidation keeps DB changes visible across the main and mirror processes. A cross-process file lock serializes SQLCipher migration/key creation; the passphrase is committed before releasing the lock.
6. DeviceMirrorBackgroundMonitor has a restartable scheduler and tears down its LiveData observer, network callback, pending retries, MIRROR-only ping jobs, and the now-idle 15-thread ping executor in the isolated :device_mirror process. Main-process monitoring/notifications and its separate ping pool are not stopped.
7. Bridge Lab tears down WidgetDeviceMonitor, HTTP workers, WebSocket push executor/server, subscriptions, watchdog/recovery callbacks, gateway ping thread, BridgeDiag heartbeat/system observers, and the Wi-Fi HUD socket/overlay. The HUD disables accessibility event delivery while OFF.
8. All three RE:Widget clients close on detach/OFF and no longer run background reconnect polling after socket close/error.

## Important ports and isolation
- 38761 Voice Bridge — unchanged and remains available.
- 38762 Voice Bridge Recovery — unchanged.
- 38764 Bridge Lab HTTP — active only while widget mode is ON.
- 38765 Bridge Lab WebSocket — active only while widget mode is ON.
- 38763 remains a diagnostic probe target, not the Bridge Lab listener.
- Main-process Device screen monitoring and notification workers are not stopped by widget OFF.

## Files changed
- Voice Bridge service and AIUI voice action page.
- Bridge Lab service, MainActivity, BridgeDiag, Wi-Fi HUD service, manifest, and instrumentation test.
- DeviceMirrorProvider, DeviceMirrorSnapshotReader, DeviceMirrorBackgroundMonitor, DatabaseInstanceManager, DatabaseKeyManager, and app manifest.
- Three RE:Widget widget sources.
- Build workflow branch/path triggers and widget source assertion.

## Validation status
- RE:Vision AIUI voice agent AIX build: success, run 49445552343.
- RE:Widget AIUI AIX build: success, run 49446034657.
- Android unit tests on the signed APK workflow passed on run 49447375548 before APK packaging.
- Latest Bridge Lab verification run is 49448022620 (in progress at checkpoint update); latest signed APK build run is 49448022733 (in progress). Results must be updated after completion.
- No physical Rokid device test has been performed. The device test must verify: voice ON, data/ping updates, voice OFF, both ports closed, no reconnect/ping activity, then voice ON again without duplicate services. Also verify the visible persistent widgets reconnect on returning from the voice agent.

## Installation order for device validation
Install the matching RE:Vision diagnostic APK first, then the Bridge Lab diagnostic APK (the latter requests RE:Vision signature permissions), then install/update the RE:Vision voice AIX and RE:Widget AIX agents. Do not use Release artifacts for this test.

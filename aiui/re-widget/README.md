# RE:Widget — persistent widgets only

A separate AIX project for the three persistent Rokid widgets. It is intentionally independent from RE:Vision Voice.

## Runtime endpoints

- HTTP widget gateway: `127.0.0.1:38764`
- Bridge Lab WebSocket: `127.0.0.1:38765`
- Voice actions: RE:Vision Voice → Diagnostic Voice Bridge `127.0.0.1:38766`

## Build and install

GitHub Actions validates and packages `RE-Widget.aix`.

1. Install with `aix.cmd install "full-path-to-RE-Widget.aix"`.
2. Run `aix.cmd device` and confirm `RE:Widget` is listed.
3. Run `scripts/apply-persistent-widget-layout.ps1` in PowerShell.
4. Verify all three widgets on the glasses.

The layout script migrates only the three known widget paths from the old RE:Vision agent ID to RE:Widget. It refuses to proceed if unrelated widgets or an unexpected grid are present.

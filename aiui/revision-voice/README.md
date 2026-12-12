# RE:Vision Voice Assistant

This directory builds the Rokid AIUI voice assistant package. It contains voice-command pages only; it does not package widgets or implement the system Wi-Fi overlay.

Responsibilities are split:
- RE:Vision Voice Assistant: voice commands and voice interaction with the Android Voice Bridge.
- Bridge Lab / RE:Widget: persistent Rokid widgets, device monitoring, Wi-Fi status, ping history, and the system Wi-Fi HUD.

The Android RE:Vision app exposes the protected DeviceMirrorProvider contract consumed by Bridge Lab. Widget status is served by Bridge Lab on its own loopback endpoints; the Voice Bridge does not serve widget dashboard data.

## Build

The GitHub Actions workflow validates the AIUI project with the Rokid AIX CLI and packages it as `RE-Vision-Voice-Assistant.aix`.

## Import

- Repository: `remorerus/Janus`
- Project: `aiui/revision-voice`
- Agent ID: `1ed8094566e1419186ef12da523676ba`

After importing the AIX package, synchronize the AIUI resource to the Rokid glasses.

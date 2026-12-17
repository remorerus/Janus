# RE:Vision Voice Assistant

This directory contains only the Rokid AIUI voice assistant project for RE:Vision.

## Separation of responsibilities

- **RE:Vision Voice Assistant / Voice Bridge:** voice recognition, voice-command routing, and command execution.
- **RE:Widget:** the separate AIUI project that declares the persistent visual widgets.
- **Bridge Lab:** the local data gateway and runtime for visual widgets and the Wi-Fi HUD. It reads the RE:Vision device mirror and performs live network/service checks.

The voice project does not declare, package, or host widgets. It does not provide the widget dashboard endpoint or the visual HUD.

## Build

GitHub Actions validates this project with the Rokid AIX CLI and packages it as `RE-Vision-Voice-Assistant.aix`.

## Import

- Repository: `remorerus/Janus`
- Project: `aiui/revision-voice`
- Agent ID: `1ed8094566e1419186ef12da523676ba`

The `.aix/agent-id` file targets the existing RE:Vision Voice Assistant agent. Import the AIX package and synchronize the AIUI resource to the Rokid glasses.

## AIUI Studio source handoff

Open this `revision-voice` directory as the editable AIUI Studio project. This directory is the source project; the `.aix` package is only a runtime export and is not the Studio source. The root page includes the guarded double-`GlobalHook` close request to Voice Bridge, and the four-digit bridge-token validation uses the corrected digit expression. Verify the home-screen transition on physical Rokid glasses.

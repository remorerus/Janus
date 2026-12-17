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

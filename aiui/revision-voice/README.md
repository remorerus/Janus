# RE:Vision Voice Assistant

This directory builds the Rokid AIUI voice assistant package. It is separate from the Android RE:Vision app and from the Android Voice Bridge / Bridge Lab services.

## Build

The GitHub Actions workflow validates the AIUI project with the Rokid AIX CLI and packages it as `RE-Vision-Voice-Assistant.aix`.

## Import

- Repository: `remorerus/Janus`
- Branch: `fix/revision-ssh-runner-bridgelab-widgets-2026-12-12`
- Project: `aiui/revision-voice`
- Agent ID: `1ed8094566e1419186ef12da523676ba`

The `.aix/agent-id` file targets the separately created Voice Assistant agent above. The package declares the three persistent Bridge Lab widgets: device status, Wi-Fi status, and ping history. It does not build or replace the Android Voice Bridge or Bridge Lab service APKs.

After importing the AIX package, synchronize the AIUI resource to the Rokid glasses.

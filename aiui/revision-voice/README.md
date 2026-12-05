# RE:Vision Voice Assistant

This directory builds the voice-only Rokid AIUI agent. Widgets are shipped separately in `aiui/revision-widget`; this package contains no widgets or visual components. It is separate from the Android RE:Vision app and from the Android Voice Bridge / Bridge Lab services.

## Build

The GitHub Actions workflow validates the AIUI project with the Rokid AIX CLI and packages it as `RE-Vision-Voice-Assistant.aix`.

## Import

- Repository: `remorerus/Janus`
- Branch: `revision-voice-assistant-2026-11-29`
- Project: `aiui/revision-voice`
- Agent ID: `2aec20a7f5fb470f852d47a3b6db8ca2`

The `.aix/agent-id` file targets the separately created Voice Assistant agent above. This package does not build or replace Android Voice Bridge or Bridge Lab.

After importing the AIX package, synchronize the AIUI resource to the Rokid glasses.

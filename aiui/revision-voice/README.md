# RE:Vision AIUI Agent — source project

This folder is the editable AIUI source project for the RE:Vision voice agent. Import this project into AIUI Studio; do not use an uploaded prebuilt AIX as the project source.

## Import into AIUI Studio

Use **Import from GitHub** and point it to this exact subdirectory:

- Repository: `https://github.com/remorerus/Janus`
- Branch: `fix/revision-hi-rokid-voice-routing-2026-12-07`
- Project directory: `aiui/revision-voice`
- GitHub folder URL: `https://github.com/remorerus/Janus/tree/fix/revision-hi-rokid-voice-routing-2026-12-07/aiui/revision-voice`

The project root is the directory containing `app.json`. Its existing AIUI agent ID is `1ed8094566e1419186ef12da523676ba`.

If the Studio's GitHub import opens the project read-only, download the repository branch and use **Local Folder** import on the extracted `aiui/revision-voice` directory. Do not select the repository root: select the folder containing this project's `app.json`.

## Project contents

- `app.json` — agent name, pages and permissions.
- `app.js` — application startup logic.
- `AGENTS.md` — agent behavior and development constraints.
- `pages/index/index.ink` — voice wake-up, native AIUI speech recognition, transcript handling and command routing.
- `pages/device-action/index.ink` — execution of the existing RE:Vision actions.
- `pages/settings`, `pages/bridge-settings`, `pages/names` — settings, Voice Bridge status and command-name configuration.

The voice-routing fix uses the native `wx.speech.startRecognition` callback. It calls `event.preventDefault()` only when the native recognition API is available, and otherwise leaves the host's default behavior intact.

## Validation

The source project passes the AIUI CLI source checks and the automated voice-routing/command-routing tests in GitHub Actions.

This directory is an AIUI source project, not the Android RE:Vision application and not the Voice Bridge / Bridge Lab service.
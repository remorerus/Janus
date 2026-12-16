# RE:Vision Voice Assistant — canonical source and build record

**Status: source of truth recorded; no AIX rebuild has been performed from this snapshot yet.**

## Canonical user-provided source

- Exact uploaded archive: `RE-Vision-Voice-Assistant-Widget-Routing-Fix.zip`
- Upload received: 2026-12-15 22:48 UTC (2026-12-16 03:48, Kazakhstan time).\n- SHA-256: `d6f6712926d6f08fa6aa8cd38f253673fdcd4b22db9b47364bec5bbc00c5f935`
- Archive root: `revision-voice/`
- Archive contents include `AGENTS.md`, `app.js`, `app.json`, `package.json`, `README.md`, `.aix/agent-id`, and pages `index`, `device-action`, `settings`, `names`, `bridge-settings`.
- Agent ID in this uploaded archive: `2aec20a7f5fb470f852d47a3b6db8ca2`.
- This upload is the authoritative starting point for the next RE:Vision AIUI voice-agent changes. Do not silently substitute an older GitHub copy or an older AIX package.

## Important source findings to resolve

The uploaded `revision-voice/AGENTS.md` says to use only the native Rokid AIUI voice path, not to create JavaScript `SpeechRecognition` / `webkitSpeechRecognition` sessions, not to request the microphone again, and not to call `event.preventDefault()` from `onVoiceWakeup`.

The uploaded `revision-voice/pages/index/index.ink` contains a diagnostic browser-recognition path, including automatic recognition on page load and a second start path from voice-wakeup / key handlers. This conflicts with the agent instructions and is a candidate cause of delayed or competing microphone startup. Treat it as a confirmed source inconsistency, not as a proven runtime root cause.

## Preserve these existing behaviours

- Keep the SSH-first command routing already present in `pages/device-action/index.ink`.
- Do not rewrite device-action, SSH execution, Windows Agent routing, Wi-Fi routing, widget routing, app identity, or unrelated pages while addressing microphone startup.
- The uploaded source's `device-action/index.ink` is the reference for the current SSH routing. Do not replace it with an older GitHub version.

## Build provenance rules

Every delivered AIX must identify:
1. Exact GitHub repository and branch.
2. Exact source commit SHA used for the build.
3. GitHub Actions workflow run ID and result (if built by Actions).
4. Artifact name and download link.
5. Agent ID and AIX file size.
6. Confirmation that the artifact was downloaded and inspected.

Never label an older AIX as a build of this source. Never report a build or GitHub publication as complete until the corresponding operation has succeeded and been verified.

## Current GitHub baseline

This tracking record is on branch `sync/revision-voice-last-user-upload-2026-12-16`, created from `build/revision-agents-2026-12-15` at commit `0407b8ff7e8aa2396afc0b9e0418f8d7b280dcef`.

The earlier AIX archive found in the Library (`RE-Vision-Voice-Assistant-AIX(1).zip`, uploaded 2026-12-15 22:08:56 UTC) predates the canonical source upload and is **not** a build of this source.

## Pending work

- Synchronize the actual source files from the canonical user upload into this branch.
- Resolve the native-AIUI versus browser-SpeechRecognition conflict with a minimal change focused on voice startup.
- Keep SSH routing unchanged.
- Run available validation and build the AIX from the resulting commit.
- Record the exact source commit and artifact provenance here.

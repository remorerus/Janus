# RE:Vision Voice Agent

This is the AIUI agent source project. It is separate from the Android RE:Vision app but lives in the same GitHub repository so both can be versioned together.

## Build

Install Node.js 20+ and the Rokid AIX CLI:

```bash
npm install -g @yodaos-pkg/aix-cli
aix check ./aiui/revision-voice
aix pack ./aiui/revision-voice -o ./dist/RE-Vision.aix
```

The GitHub Actions workflow validates this project, packages the resulting `.aix`, and publishes it as a downloadable workflow artifact.

## Import to AIUI Studio

This branch is prepared as an update to the existing agent «Ревижн», not as a new agent.

- Repository: `remorerus/Janus`
- Branch: `revision-aiui-widget-routing-c54-2026-11-29`
- Directory: `aiui/revision-voice`
- Existing Agent ID: `c54c14a5-db8e-4db5-9ca5-cccdfc11c74a`

The stable Agent ID is stored in `.aix/agent-id`. Keep this file in source control. When importing the built `RE-Vision.aix`, update the existing «Ревижн» agent and preserve this ID; do not create a second agent.

After publishing/updating the AIUI resource, synchronize the glasses resources through the Rokid app.

## Current milestone

The agent uses the authenticated local Android Voice Bridge at `127.0.0.1:38761`. Verify localhost routing on the actual Rokid glasses before relying on commands. The four-digit PIN is currently stored in AIUI settings; automatic pairing is not yet implemented.

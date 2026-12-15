# RE:Vision checkpoint — 2026-12-15

## Current confirmed state

- The SSH Agent command manager is working normally after the user removed extra/unwanted command entries from the SSH command catalog.
- The runtime message `HTTP 502` containing an upstream `HTTP 409 Conflict` was caused by ambiguous matching involving extra command entries. After those entries were deleted by the user, the issue stopped.
- Do not treat this as a remaining code defect. Do not change phrase matching or delete/merge any more commands unless a new reproducible issue is reported.
- The user confirmed the cleanup and successful result on 2026-12-15.

## SSH manager JavaScript fix

- Earlier browser error: `Uncaught SyntaxError: Identifier 'sshRequestPollTimer' has already been declared`.
- The first attempted fix removed a duplicate polling block from `ssh-agent/Revision.SshAgent.Service/Program.cs`, commit `94098a59027aa254185706f48262070b434ce2cb`. That did not fix the manager page because the actual duplicate was also present in the Windows Agent manager source.
- Correct fix: removed the second complete SSH request polling block from `windows-agent/Revision.WindowsAgent/Program.cs`, retaining the first block and leaving one declaration of `sshRequestPollTimer`.
- Corrective commit: `0815f2003fee0e98abdae79acd8583c7633b8228` — “Remove duplicate SSH polling block from Windows Agent manager”.
- The source was checked after the edit: exactly one declaration of `let sshRequestPollTimer=null,sshRequestPollInFlight=false;` remains in that Windows Agent source file.

## Build and installer

- Branch: `feature/revision-ssh-full-windows-agent-migration-from-141`
- Combined Windows Agent + SSH Agent workflow run: #229, run ID `49435009734`.
- Commit built: `0815f2003fee0e98abdae79acd8583c7633b8228`.
- CI conclusion: success.
- Artifact: `RE-Vision-Windows-Agent-vNext-Installer-win-x64`, artifact ID `16831060871`.
- Combined installer delivered: `RE-Vision-Windows-Agent-SSH-Setup.exe`.
- Installer SHA-256 reported from the downloaded build: `28E6733584862B9F2A14516403E583FA62D35AB23B420B653AC39D6C5FE6C042`.

## Command catalog preservation

- Canonical SSH catalog path: `%ProgramData%\\WinSshAgent\\commands.json`.
- At the earlier diagnostic checkpoint it contained 12 entries. Later the user removed extra entries that had appeared and confirmed normal operation.
- Do not restore the earlier extra entries or overwrite the current catalog from an old backup.
- The legacy `%ProgramData%\\REVisionSshAgent\\commands.json` is separate and must not be deleted or merged without explicit approval.
- The manager JavaScript fix does not require changing catalog contents.

## Diagnostic interpretation

- `HTTP 409 Conflict` from `/v1/ssh-manager/execute` is intentionally returned when one spoken phrase matches multiple saved commands; no command is executed in that case.
- The PowerShell runner surfaces that upstream conflict as an `Invoke-RestMethod` error, shown to the glasses as HTTP 502.
- In this incident the user removed the unwanted entries and the conflict stopped. The user's confirmation is the final operational verification; no claim is made that a physical-device test was performed by CI.

## Next-session starting point

1. Treat SSH manager JavaScript duplicate-declaration issue as fixed in commit `0815f2003fee0e98abdae79acd8583c7633b8228`.
2. Treat the extra-command / ambiguous-phrase incident as resolved by the user's catalog cleanup.
3. Preserve the current SSH command catalog as-is.
4. If a new conflict appears, inspect only the exact phrase and currently saved matching entries before proposing edits. Do not remove working entries speculatively.

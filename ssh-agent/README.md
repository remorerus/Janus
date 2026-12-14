# RE:Vision Win SSH Agent

## Architecture

The SSH command path is independent of the Windows Agent executor:

1. RE:Vision connects to the paired PC using Windows OpenSSH (TCP 22), the saved SSH username, Android Keystore key and pinned host key.
2. The SSH session launches `C:\Program Files\REVision SSH Agent\run-ssh-command.ps1`.
3. The runner sends the phrase to the loopback-only `REVisionSshAgent` Windows service at `127.0.0.1:47831`, authenticated with the protected local service token.
4. The SSH service reads the canonical `%ProgramData%\WinSshAgent\commands.json` and executes the action itself in the active Windows console session.
5. The service returns explicit `REVISION_SSH_EXECUTOR=REVisionSshAgent` and command/action result markers.

Windows Agent remains installed for existing pairing and discovery functions. SSH phrase execution and SSH system actions do not call the Windows Agent execution API.

## Supported command functions

The independent executor carries over the Windows Agent catalog action handlers:

- `app` — launch EXE with arguments and working directory.
- `bat` — run BAT files.
- `close` — close/stop the target process.
- `restart` — stop and relaunch the target application.
- `media` — global media keys or player-specific actions.
- `hotkey` — validated keyboard combinations.
- `window` — focus, minimize, maximize, restore, close, next and previous.
- `script` — PowerShell and CMD scripts.
- System actions over SSH: lock, shutdown, restart and cancel-shutdown.

Window, keyboard, media and application actions are launched in the active console session by the SSH service, not by the SSH shell process in a non-interactive session.

## Data and safety

- Canonical SSH catalog: `%ProgramData%\WinSshAgent\commands.json`.
- Legacy `%ProgramData%\REVisionSshAgent\commands.json` is imported only when the canonical WinSshAgent catalog is missing or empty. The legacy source and any empty-destination backup are preserved.
- Catalog writes retain a verified backup.
- The service listens only on loopback TCP 47831.
- The runner authenticates using `%ProgramData%\WinSshAgent\service.token`; the installer protects it with Windows ACLs.
- SSH host-key pinning and Android Keystore SSH authentication remain unchanged.
- Windows Agent is not removed or unpaired. Existing Windows Agent commands and catalog are left intact.

## Install

Run `install-ssh-agent.ps1` elevated. It installs the independent `REVisionSshAgent` Windows service. The main Start Menu shortcut opens the full SSH command editor hosted by that service. The older WinForms editor remains available under “RE-Vision SSH Legacy Editor” for basic legacy commands only; do not use it to edit catalogs containing advanced `media`, `hotkey` or `window` entries. It does not delete the Windows Agent service or saved catalogs.

The SSH command editor web page is available locally at:

`http://127.0.0.1:47831/ssh-manager`

Windows OpenSSH Server must be installed and running, and the RE:Vision public key must be present in `authorized_keys` for the configured SSH user.

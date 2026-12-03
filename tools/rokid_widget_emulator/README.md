# Offline Rokid widget command model

This package models the *observed command sequence* from 2026-12-02 without
physical glasses. It is separate from the Android Voice Bridge emulator.

## Commands modelled

The real PowerShell commands observed on the user's PC:

```powershell
aix.cmd launch-widget "C:\Users\Administrator\Downloads\RE-Vision-Voice-Assistant.aix" widgets/bridge-status/index --position 0
aix.cmd widget-layout show
```

The simulator equivalent (from the repository root):

```powershell
python -m tools.rokid_widget_emulator.emulator launch-widget aiui/revision-voice widgets/bridge-status/index --position 0
python -m tools.rokid_widget_emulator.emulator widget-layout show
python -m tools.rokid_widget_emulator.emulator launch-widget aiui/revision-voice widgets/wifi-connection/index --position 1
python -m tools.rokid_widget_emulator.emulator widget-layout show
```

Use `--state .\scratch\widget-state.json` before the subcommand to isolate
runs. Delete that scratch file to reset the simulator.

## What it can establish

- Whether a widget path exists in the selected `app.json`.
- The manifest's declared `family` and `placement`.
- A reproducible model of placing bridge-status at position 0 and Wi-Fi at 1.
- A local layout report and command history in JSON.

## Important limits

This is **not** Rokid's proprietary `aix.cmd`, AIUI Studio, Widget Control,
or the glasses' widget host. It cannot establish actual device slot rules,
whether positions are bottom/top, whether a collision replaces another
widget, or whether install/update clears persisted placement. The model's
install-retention behavior is an explicit assumption, not a verified Rokid
contract. The actual result must be compared with `aix.cmd widget-layout show`
on the glasses when available.

The existing Android Voice Bridge emulator tests the Android service and
localhost endpoints. It cannot execute Rokid's AIUI widget runtime or the
system AssistServer.

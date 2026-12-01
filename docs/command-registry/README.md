# RE:Vision Command Registry

Versioned interchange format shared by the native Android command manager and the Windows editor.

## Contract

- Schema version: `1`
- Android bridge: authenticated `GET /commands/registry` and `PUT /commands/registry`
- Maximum document size: 64 KiB
- Maximum commands: 500
- Stable `id` identifies a record; `actionId` identifies the RE:Vision runtime action.
- `name`, `phrases`, and `ssid` preserve the user's original spelling and capitalization.
- Matching is case-insensitive and ignores punctuation/spacing differences; stored text is never lowercased.
- `params` contains action-specific values. `ssid` is an optional convenience field for Wi-Fi-related commands.
- The editor changes metadata only. It does not execute actions or alter saved Wi-Fi networks.

## Example

```json
{
  "schemaVersion": 1,
  "revision": 0,
  "updatedAt": 0,
  "commands": [
    {
      "id": "wifi-connect-home",
      "actionId": "wifi_connect",
      "name": "Подключись к Домашняя сеть",
      "phrases": ["Подключи Домашнюю сеть", "Переключись на Домашняя сеть"],
      "ssid": "Home_Network",
      "params": {},
      "enabled": true
    }
  ]
}
```

## Safety and synchronization

Android persists the complete document in app-private preferences after validation and a synchronous commit. Every bridge read/write requires the existing RE:Vision Voice Bridge token. The bridge does not expose this registry on a LAN interface.

The Windows editor currently imports and exports this exact JSON document. It does not claim live synchronization with the glasses: a transfer channel must be explicitly paired and verified before automatic sync is enabled.

## Current supported action IDs

`list`, `status`, `wake`, `shutdown`, `wifi_enable`, `wifi_disable`, `wifi_toggle` (internal compatibility), `wifi`, `wifi_connect`, `wifi_status`, `wifi_list`, `wifi_names`, `bridge_settings`, `show_widget`, `windows_status`, `windows_lock`, `windows_launch`, `windows_ssh_launch`, `windows_shutdown` (legacy; normalized to `shutdown`), `windows_restart`, `windows_cancel_shutdown`, `open_app`.

The first Android read seeds one record per currently declared action ID. This is the supported action list, not a claim that every possible natural-language phrase has already been extracted from every AIUI description or Windows command catalog. Users add their preferred phrase variants in the manager.

## Typical records

Wi-Fi command bound to a trusted SSID:

```json
{
  "id": "wifi-home",
  "actionId": "wifi_connect",
  "name": "Подключись к Домашней сети",
  "phrases": ["Переключись на Домашнюю сеть"],
  "ssid": "Home_Network",
  "params": {},
  "enabled": true
}
```

Windows command with an explicit target and phrase passed to Windows Agent:

```json
{
  "id": "windows-pause-aimp",
  "actionId": "windows_launch",
  "name": "Пауза AIMP на Studio",
  "phrases": ["Поставь AIMP на паузу, Studio"],
  "deviceName": "Studio Local",
  "params": { "commandPhrase": "Пауза AIMP" },
  "enabled": true
}
```

## Transfer between glasses and Windows

1. On the glasses: RE:Vision → More → Менеджер команд → Экспорт каталога для Windows.
2. Open `tools/command-manager/index.html` in a desktop browser and import that JSON.
3. Edit and save/download the JSON.
4. On the glasses: Менеджер команд → Импорт каталога с ПК. The app asks for confirmation before replacing the current registry.

The Windows editor is offline and does not require an installed application. It uses the browser's file picker and downloads. No direct network access to the glasses is enabled in this version.

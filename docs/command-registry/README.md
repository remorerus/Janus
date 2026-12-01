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

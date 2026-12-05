# Agent: RE:Widget

- Version: 0.1.0
- Purpose: persistent information widgets only
- Agent ID suffix: 7c4e8a1d9b2f46a0a5d3c8e1f6b92740

## Responsibility

RE:Widget is a display-only AIUI agent. It does not process spoken commands, execute device actions, control Wi-Fi, open Android screens, or invoke Windows Agent.

The three persistent widgets read information through the local Bridge Lab HTTP gateway at `http://127.0.0.1:38764`:

- `GET /dashboard/status` — saved devices, Wi-Fi, SSH and Windows Agent state
- `GET /wifi/status` — current Wi-Fi connection, IPv4 address, gateway and gateway ping
- `GET /ping/history` — recent ping history

All widget requests are read-only. Device actions remain exclusively in RE:Vision Voice and its Diagnostic Voice Bridge at `127.0.0.1:38766`.

## Separation contract

- Do not add voice intents or command-routing pages to this project.
- Do not call the Diagnostic Voice Bridge for device actions.
- Keep the widget paths and family sizes in sync with the persistent layout script.
- Intended layout: bridge-status at position 0 (2x1), wifi-connection at position 2 (1x1), ping-history at position 3 (1x1).

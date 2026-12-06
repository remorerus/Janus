# RE:Vision Bridge Lab: карта локальных каналов

Эта заметка фиксирует фактические адреса в исходниках текущей ветки и назначение каждого канала.

## Маршрут системного overlay

`aiui/revision-voice/widgets/bridge-status/index.ink` — AIUI overlay-плашка статуса. После обновления исходника она:

1. Сначала открывает WebSocket `ws://127.0.0.1:38763/bridge?token=revision-lab-only&client=aiui-overlay`.
2. Отправляет JSON `{"type":"command","command":"status"}`.
3. При ответе `service=RevisionBridgeLab` показывает состояние именно Bridge Lab.
4. Если Bridge Lab не отвечает, проверяет старые HTTP endpoints отдельно и явно помечает их как резервные: основной Voice Bridge (38761) или recovery endpoint (38762).

## Три Android loopback endpoint

| Порт | Компонент | Транспорт | Назначение |
|---|---|---|---|
| 38761 | `VoiceBridgeAccessibilityService` | HTTP | Основной Voice Bridge приложения RE:Vision |
| 38762 | `VoiceBridgeRecoveryService` | HTTP | Минимальный канал восстановления и открытия системных настроек |
| 38763 | `LocalBridgeService` в модуле `bridge-lab` | WebSocket | Лабораторный канал Bridge Lab |

Важно: 38763 не является HTTP endpoint. В нём используется WebSocket и команда `status`; обычный `wx.request(.../health)` к этому порту не является правильной проверкой.

## Где находится код

- `app/` — Android-приложение RE:Vision, включая основной Voice Bridge и recovery endpoint.
- `bridge-lab/` — отдельный Android-модуль Bridge Lab, который поднимает WebSocket на loopback-порту 38763.
- `aiui/bridge-lab/` — исходники голосового тестового агента Bridge Lab; он уже использует WebSocket на 38763.
- `aiui/revision-voice/widgets/bridge-status/` — исходники системного overlay-плашки; сейчас Bridge Lab проверяется первым, прежние endpoint оставлены только как явно подписанный fallback.
- `ping/` и корневые Gradle-файлы — зависимости и конфигурация Android Studio проекта.

## Граница проверки

Наличие правильного маршрута подтверждено чтением исходников и изменением AIUI overlay-кода. Это ещё не доказывает, что соединение успешно работает на самих очках: для этого нужен запуск Bridge Lab и проверка плашки на устройстве. Статический lab-токен предназначен только для лабораторного контура; не переносить его в production как постоянную схему сопряжения.

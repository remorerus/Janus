# RE:Vision Windows Agent / Win SSH Agent — Save Point

**Дата:** 2026-12-15  
**Тип изменения:** только документация; код и пользовательские данные не менялись.

## Цель

Различать и проверять два маршрута голосовых команд:
- Windows Agent — штатные команды ПК через защищённый HTTP API.
- Win SSH Agent — пользовательские фразы через Windows OpenSSH Server и SSH runner.

Успешное выключение ПК само по себе НЕ доказывает работу SSH: это может быть штатная команда Windows Agent. Нужны отдельные следы SSH-сессии и runner.

## Ограничения пользователя

- Не ломать рабочий Windows Agent ради SSH-тестов.
- Не удалять команды, aliases, pairing, ключи или данные.
- Не переписывать каталоги вслепую; сначала backup, исходники и резервные копии сохранять.
- Не добавлять имя ПК в произносимую фразу/поле фразы: устройство определяется привязкой/контекстом.
- Aliases — короткие слова/фрагменты, которые реально слышит распознавание (пример: «аип»), а не длинные полные фразы, конфликтующие после обновления списка.
- Для типа «Сценарий PowerShell/CMD» нужен непустой текст сценария.
- Не менять Android APK, AIX, Bridge Lab, виджеты или Voice Bridge без отдельного согласования.

## Архитектура по исходному коду

### Windows Agent
- Служба: REVisionWindowsAgent.
- EXE: C:\Program Files\REVision Windows Agent\Revision.WindowsAgent.exe.
- HTTP: http://127.0.0.1:47821; discovery UDP: 47822.
- Панель: http://127.0.0.1:47821/manager.
- Голосовая команда Windows Agent: POST /v1/command/execute.
- Прямые действия Android-клиента: shutdown, restart, cancel-shutdown, lock через /v1/command/{action}.

### Win SSH Agent
1. Android RE:Vision подключается по SSH к Windows OpenSSH Server (обычно TCP 22) с ключом Android Keystore.
2. Вызывает runner C:\Program Files\REVision Windows Agent\run-ssh-command.ps1 с параметром -PhraseBase64.
3. Runner декодирует фразу и вызывает POST http://127.0.0.1:47821/v1/ssh-manager/execute.
4. Windows Agent ищет точную основную фразу или alias в SSH-каталоге и запускает действие в активной пользовательской сессии.
5. Runner возвращает маркеры REVISION_SSH_COMMAND=... и REVISION_SSH_EXECUTED=....

SSH Agent не является отдельным SSH-сервером и не исполняет команды сам. OpenSSH принимает соединение; runner передаёт фразу локальному Windows Agent; Windows Agent владеет каталогом и механизмом запуска.

### Каталог
- Канонический SSH-каталог: %ProgramData%\WinSshAgent\commands.json.
- Старый legacy-каталог: %ProgramData%\REVisionSshAgent\commands.json.
- Legacy импортируется только при пустом каноническом каталоге; исходный legacy-файл и backups не удалять.
- API каталога: GET/PUT /v1/ssh-manager/commands.
- API исполнения: POST /v1/ssh-manager/execute.
- Редактор должен читать/писать через API, чтобы UI и исполнитель использовали одну копию каталога.

## История и изменения

### Историческая проблема (25 ноября)
- sshd был Running; runner существовал.
- AIMP: C:\Program Files\AIMP\AIMP.exe.
- Старый %ProgramData%\REVisionSshAgent\commands.json был повреждён: встречалась вложенная структура SyncRoot вместо плоского массива, русские фразы отображались с неверной кодировкой.
- Пользователь просил сохранить работающий Windows Agent (он уже открывал AIMP) и проверять SSH отдельно.
- Старые тестовые фразы: «открой аимп», «Ревижн, открой AIMP через SSH». Это исторические данные, не доказательство текущего SSH.

### Унификация каталога (14 декабря)
SSH-редактор переведён на локальный API Windows Agent. Канонический каталог — %ProgramData%\WinSshAgent\commands.json. Старый каталог импортируется только если новый пуст; исходник и backup не удаляются. После PUT редактор должен сделать GET и сверить результат.

### Исправление Base64 runner
Commit 3ba72121efb2ae9f96ec8d37437d5c951db7f2e5 изменил ssh-agent/run-ssh-command.ps1:
- Раньше валидатор принимал только URL-safe Base64 и отвергал стандартные символы +, /, =.
- Теперь принимаются стандартный и URL-safe Base64, с необязательным padding.
- Добавлены проверки неверной длины и ошибок декодирования.
- После декодирования runner обращается к /v1/ssh-manager/execute.
- Этот commit исправляет runner; не приписывать ему изменения Android-маршрутизации или основной логики Windows Agent.

### Сборка
- Ветка: fix/revision-ssh-unified-installer-2026-12-14.
- HEAD до этого документа: 1f4ee456fe04b76a06e4cbc73e39f3a51fbcc26f.
- Родительский функциональный fix: 3ba72121efb2ae9f96ec8d37437d5c951db7f2e5.
- Actions run #6: 49365507392, workflow Combined Windows + SSH Installer, conclusion success.
- Artifact RE-Vision-Windows-SSH-Agent-Combined-Installer-win-x64, ID 16796676647, ZIP 80,288,074 bytes, digest sha256:cbcc4628d742116b2a6bf1d0094f7f742725cac58be9f4c0ac4d724f6da683b8.
- CI success не доказывает скачивание, установку или физический тест на STUDIO PC. Это не подтверждено.

## Последний тест: маршрут не доказан

Пользователь сообщил:
- Команда сохранялась, но после «Обновить список» могла исчезнуть; проблема была не только с AIMP, а с любой командой.
- Для старого типа сценария появлялось сообщение о необходимости текста PowerShell/CMD.
- В последнем тесте «пока только выключение ПК работает».
- Внизу интерфейса был пункт shutdown.
- «Отвечает Windows Agent постоянно».

Вывод: неизвестно, проходила ли команда через SSH. shutdown может быть штатным endpoint Windows Agent /v1/command/shutdown. Не объявлять SSH исправным по этому результату.

## Что говорят исходники о сохранении

- API PUT валидирует до 100 команд, основную фразу и до 12 aliases; проверяет уникальность нормализованных фраз.
- API GET читает канонический каталог; execute возвращает 404 при отсутствии совпадения и 409 при нескольких совпадениях.
- Desktop SSH editor SaveCurrent требует текст для script и путь к EXE для app actions; Persist выполняет PUT, затем GET и сверяет количество, ID и phrase.
- В desktop editor, просмотренном в этой ветке, форма сохраняет одну основную phrase; README web manager описывает aliases. Не предполагать, что desktop и web интерфейсы идентичны. Установить, каким интерфейсом пользователь фактически пользуется.
- Если API GET содержит запись, а UI её не показывает — искать UI mapping/refresh, не переписывать каталог.
- Если API GET пуст после успешного PUT — диагностировать persistence/path и HTTP status/body.

## Последнее известное состояние STUDIO PC (перепроверить; PID меняется)

- Windows 10 Pro 1909, build 18363; PowerShell 5.1.
- Ранее REVisionWindowsAgent была Running/Automatic; процесс Revision.WindowsAgent.exe, исторический PID 3664.
- sshd ранее был Running.
- AIMP path: C:\Program Files\AIMP\AIMP.exe.
- Порты: TCP 47821 (Windows Agent), TCP 22 (OpenSSH), UDP 47822 (discovery).
- Фактическое состояние процессов, портов, файлов и каталогов на момент этого Save Point заново не снималось.

## Следующий план — по одному этапу, без изменений до сбора фактов

1. Снимок состояния: служба и PID Windows Agent/sshd; слушатели TCP 47821/22; версии и SHA256 EXE/runner.
2. Backup: скопировать оба каталога команд до любых изменений; ничего не очищать.
3. Сверка: получить SSH catalog через API GET и сравнить с интерфейсом.
4. Проверка persistence: сохранить одну безопасную тестовую команду; проверить PUT, затем GET, «Обновить список», закрыть/открыть редактор и снова GET. Сверить ID, phrase, aliases.
5. Доказательство SSH: выполнить безопасную фразу через голосовой путь, не через кнопку Windows Agent. Нужны SSH-сессия, runner output REVISION_SSH_COMMAND=<name>, REVISION_SSH_EXECUTED=True и вызов /v1/ssh-manager/execute.
6. Отдельно выполнить Windows Agent test и сравнить следы. Не использовать shutdown/restart как первый тест.
7. Исправлять только доказанный слой: Android SSH client/host/port/key/runner; Base64; catalog matching; API persistence; UI refresh; active user session. Не менять несколько слоёв одновременно.

### Read-only команды PowerShell

```powershell
Get-CimInstance Win32_Service |
  Where-Object { $_.Name -in 'REVisionWindowsAgent','sshd' } |
  Select-Object Name, State, StartMode, ProcessId

Get-CimInstance Win32_Process |
  Where-Object { $_.Name -match 'Revision|ssh' } |
  Select-Object ProcessId, Name, ExecutablePath, CommandLine

Get-NetTCPConnection -State Listen -ErrorAction SilentlyContinue |
  Where-Object { $_.LocalPort -in 22,47821 } |
  Select-Object LocalAddress, LocalPort, OwningProcess

$paths = @(
  'C:\Program Files\REVision Windows Agent\Revision.WindowsAgent.exe',
  'C:\Program Files\REVision Windows Agent\run-ssh-command.ps1'
)
foreach ($path in $paths) {
  if (Test-Path $path) {
    Get-Item $path | Select-Object FullName, Length, LastWriteTime
    Get-FileHash $path -Algorithm SHA256
  } else { "MISSING: $path" }
}
```

Эти команды только читают состояние; не останавливают службы, не удаляют процессы и не меняют каталоги.

## Открытые вопросы

1. Последний тест шёл через web manager или desktop SSH editor?
2. Установлен ли Actions run #6 installer на STUDIO PC?
3. Какая версия Windows Agent/runner реально установлена сейчас?
4. При исчезновении команды пропадает ли она уже из API GET или только из UI?
5. shutdown был выполнен через Windows Agent endpoint или SSH runner?
6. Есть ли в текущих логах SSH output markers и вызов /v1/ssh-manager/execute?
7. Какие aliases реально находятся в каноническом JSON?

## Правило для следующей сессии

Сначала перечитать этот Save Point и сверить GitHub HEAD и физическое состояние ПК. Не просить пользователя повторять известные сведения. Не считать artifact установленным без подтверждения. Не считать команду SSH-командой по названию или успешному действию — требовать доказательства SSH-сессии и runner. Каждое будущее изменение фиксировать: причина, файлы, commit SHA, Actions run/artifact, хэш, статус установки и результат физического теста.

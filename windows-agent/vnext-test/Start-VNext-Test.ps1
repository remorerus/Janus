# RE:Vision Windows Agent vNext — isolated side-by-side test launcher.
# Does NOT install/replace a Windows service and does NOT write to live SSH data.
# Run from an elevated Windows PowerShell 5.1 window.

$ErrorActionPreference = 'Stop'
$exe = Join-Path $PSScriptRoot 'Revision.WindowsAgent.exe'
if (-not (Test-Path -LiteralPath $exe -PathType Leaf)) {
    throw "Не найден файл агента: $exe"
}

$port = 47831
$listener = Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue
if ($listener) {
    throw "Порт $port уже занят. Текущий агент не затрагиваю; сначала проверь, кто слушает этот порт."
}

$testData = Join-Path $env:ProgramData 'RevisionWindowsAgent-VNextTest'
$testSshData = Join-Path $env:ProgramData 'WinSshAgent-VNextTest'
New-Item -ItemType Directory -Path $testData, $testSshData -Force | Out-Null

$liveCatalog = Join-Path $env:ProgramData 'RevisionWindowsAgent\commands.json'
$testCatalog = Join-Path $testData 'commands.json'
if (-not (Test-Path -LiteralPath $testCatalog)) {
    if (Test-Path -LiteralPath $liveCatalog) {
        $source = Get-Content -LiteralPath $liveCatalog -Raw -ErrorAction Stop
        $parsed = $source | ConvertFrom-Json -ErrorAction Stop
        if ($null -eq $parsed -or $parsed -isnot [System.Array] -or $parsed.Count -gt 100) {
            throw 'Текущий commands.json не похож на допустимый массив команд. Копирование и запуск отменены.'
        }
        Copy-Item -LiteralPath $liveCatalog -Destination $testCatalog -ErrorAction Stop
        $sourceHash = (Get-FileHash -LiteralPath $liveCatalog -Algorithm SHA256).Hash
        $copyHash = (Get-FileHash -LiteralPath $testCatalog -Algorithm SHA256).Hash
        if ($sourceHash -ne $copyHash) {
            throw 'Контрольная сумма тестовой копии не совпала с оригиналом. Запуск отменён.'
        }
        Write-Host "Скопирован каталог команд: $($parsed.Count) записей. Оригинал не изменялся." -ForegroundColor Green
    }
    else {
        '[]' | Set-Content -LiteralPath $testCatalog -Encoding UTF8
        Write-Host 'Текущий каталог не найден; создан пустой тестовый каталог.' -ForegroundColor Yellow
    }
}
else {
    Write-Host 'Используется ранее созданная тестовая копия commands.json.' -ForegroundColor Yellow
}

$liveSshCatalog = Join-Path $env:ProgramData 'WinSshAgent\\commands.json'
$testSshCatalog = Join-Path $testSshData 'commands.json'
if (-not (Test-Path -LiteralPath $testSshCatalog)) {
    if (Test-Path -LiteralPath $liveSshCatalog) {
        Copy-Item -LiteralPath $liveSshCatalog -Destination $testSshCatalog -ErrorAction Stop
        $sourceHash = (Get-FileHash -LiteralPath $liveSshCatalog -Algorithm SHA256).Hash
        $copyHash = (Get-FileHash -LiteralPath $testSshCatalog -Algorithm SHA256).Hash
        if ($sourceHash -ne $copyHash) {
            Remove-Item -LiteralPath $testSshCatalog -Force -ErrorAction SilentlyContinue
            throw 'Контрольная сумма тестовой копии SSH-каталога не совпала с оригиналом. Запуск отменён.'
        }
        Write-Host 'Скопирован SSH-каталог WinSshAgent. Оригинал не изменялся.' -ForegroundColor Green
    }
    else {
        '[]' | Set-Content -LiteralPath $testSshCatalog -Encoding UTF8
        Write-Host 'Рабочий SSH-каталог WinSshAgent не найден; создан пустой тестовый каталог.' -ForegroundColor Yellow
    }
}
else {
    Write-Host 'Используется ранее созданная тестовая копия SSH-каталога.' -ForegroundColor Yellow
}

$stateFile = Join-Path $testData 'test-process.json'
if (Test-Path -LiteralPath $stateFile) {
    $oldState = Get-Content -LiteralPath $stateFile -Raw | ConvertFrom-Json
    $oldProcess = Get-CimInstance Win32_Process -Filter "ProcessId = $([int]$oldState.pid)" -ErrorAction SilentlyContinue
    if ($oldProcess -and $oldProcess.ExecutablePath -ieq $exe) {
        throw "Тестовый экземпляр уже запущен (PID $($oldState.pid)). Останови его через Stop-VNext-Test.ps1."
    }
}

$stdout = Join-Path $testData 'agent.stdout.log'
$stderr = Join-Path $testData 'agent.stderr.log'
$names = @(
    'REVISION_AGENT_PORT',
    'REVISION_AGENT_DISCOVERY_PORT',
    'REVISION_AGENT_DATA_DIR',
    'REVISION_SSH_DATA_DIR',
    'REVISION_AGENT_SERVICE_NAME',
    'REVISION_AGENT_LOOPBACK_ONLY'
)
$oldValues = @{}
foreach ($name in $names) { $oldValues[$name] = [Environment]::GetEnvironmentVariable($name, 'Process') }

try {
    $env:REVISION_AGENT_PORT = [string]$port
    $env:REVISION_AGENT_DISCOVERY_PORT = '0'
    $env:REVISION_AGENT_DATA_DIR = $testData
    $env:REVISION_SSH_DATA_DIR = $testSshData
    $env:REVISION_AGENT_SERVICE_NAME = 'REVisionWindowsAgentVNextTest'
    $env:REVISION_AGENT_LOOPBACK_ONLY = 'true'
    $process = Start-Process -FilePath $exe -WorkingDirectory $PSScriptRoot -PassThru -WindowStyle Hidden -RedirectStandardOutput $stdout -RedirectStandardError $stderr
}
finally {
    foreach ($name in $names) {
        [Environment]::SetEnvironmentVariable($name, $oldValues[$name], 'Process')
    }
}

$ready = $false
for ($i = 0; $i -lt 40; $i++) {
    if ($process.HasExited) { break }
    try {
        $status = Invoke-RestMethod -Uri "http://127.0.0.1:$port/v1/status" -TimeoutSec 2
        $ready = $true
        break
    }
    catch { Start-Sleep -Milliseconds 500 }
}

if (-not $ready) {
    if ($process -and -not $process.HasExited) { Stop-Process -Id $process.Id -Force -ErrorAction SilentlyContinue }
    $details = ''
    if (Test-Path -LiteralPath $stderr) { $details = Get-Content -LiteralPath $stderr -Raw }
    throw ("Тестовый агент не запустился. Лог ошибки:" + [Environment]::NewLine + $stderr + [Environment]::NewLine + $details)
}

@{
    pid = $process.Id
    executable = $exe
    startedUtc = [DateTime]::UtcNow.ToString('o')
    port = $port
} | ConvertTo-Json | Set-Content -LiteralPath $stateFile -Encoding UTF8

Write-Host ''
Write-Host 'Тестовый RE:Vision Windows Agent запущен.' -ForegroundColor Green
Write-Host "Панель: http://127.0.0.1:$port/manager" -ForegroundColor Cyan
Write-Host "Тестовые команды: $testCatalog"
Write-Host "Тестовые SSH-данные: $testSshData"
Write-Host 'Служба REVisionWindowsAgent и рабочий SSH Agent не остановлены и не заменены.'
Write-Host 'Для завершения тестового экземпляра запусти Stop-VNext-Test.ps1.'
Start-Process "http://127.0.0.1:$port/manager"

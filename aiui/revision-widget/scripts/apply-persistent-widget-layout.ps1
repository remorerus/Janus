$ErrorActionPreference = "Stop"

$AgentId = "develop.rokid.agent.7c4e8a1d9b2f46a0a5d3c8e1f6b92740"
$BridgePath = "widgets/bridge-status/index"
$WifiPath = "widgets/wifi-connection/index"
$PingHistoryPath = "widgets/ping-history/index"
$DevelopUri = "content://com.rokid.aiui.develop"
$TempConfig = Join-Path $env:TEMP "re-widget-persistent-widget-config.json"

function Convert-DevelopResult {
    param([object[]]$OutputLines)

    $raw = ($OutputLines | ForEach-Object { [string]$_ }) -join [Environment]::NewLine
    $trimmed = $raw.Trim()
    if ($trimmed.StartsWith("{")) {
        return ($trimmed | ConvertFrom-Json)
    }

    $matches = [regex]::Matches($raw, 'result_data\s*=')
    if ($matches.Count -ne 1) {
        throw "Ожидалось ровно одно поле result_data в ответе Android:" + [Environment]::NewLine + $raw
    }

    $start = $matches[0].Index + $matches[0].Length
    $tail = $raw.Substring($start).TrimStart()
    if (-not $tail.StartsWith("{")) {
        throw "result_data не содержит JSON-объект:" + [Environment]::NewLine + $raw
    }

    $depth = 0
    $quoted = $false
    $escaped = $false
    for ($i = 0; $i -lt $tail.Length; $i++) {
        $character = $tail[$i]
        if ($quoted) {
            if ($escaped) { $escaped = $false }
            elseif ($character -eq '\') { $escaped = $true }
            elseif ($character -eq '"') { $quoted = $false }
        }
        elseif ($character -eq '"') { $quoted = $true }
        elseif ($character -eq '{') { $depth++ }
        elseif ($character -eq '}') {
            $depth--
            if ($depth -eq 0) {
                return ($tail.Substring(0, $i + 1) | ConvertFrom-Json)
            }
        }
    }
    throw "Неполный JSON в result_data:" + [Environment]::NewLine + $raw
}

$script:AdbExecutable = $null
$adbCommand = Get-Command adb -ErrorAction SilentlyContinue
if ($adbCommand) {
    if ($adbCommand.Source) { $script:AdbExecutable = $adbCommand.Source }
    elseif ($adbCommand.Path) { $script:AdbExecutable = $adbCommand.Path }
}
if (-not $script:AdbExecutable) {
    $adbCandidates = @()
    if ($env:ANDROID_HOME) { $adbCandidates += (Join-Path $env:ANDROID_HOME "platform-tools/adb.exe") }
    if ($env:ANDROID_SDK_ROOT) { $adbCandidates += (Join-Path $env:ANDROID_SDK_ROOT "platform-tools/adb.exe") }
    $adbCandidates += @("C:\platform-tools\adb.exe", (Join-Path $PSScriptRoot "adb.exe"))
    foreach ($candidate in $adbCandidates) {
        if (Test-Path -LiteralPath $candidate -PathType Leaf) {
            $script:AdbExecutable = $candidate
            break
        }
    }
}
if (-not $script:AdbExecutable) {
    throw "Не найден adb.exe. Проверь C:\platform-tools или добавь Android platform-tools в PATH."
}
Write-Host "ADB: $script:AdbExecutable"

function Invoke-Adb {
    param([string[]]$Arguments)

    # Windows PowerShell 5.1 can promote native stderr text to a terminating
    # NativeCommandError when ErrorActionPreference is Stop. Capture the process
    # exit code explicitly and restore the caller's preference afterwards.
    $previousPreference = $ErrorActionPreference
    try {
        $ErrorActionPreference = "Continue"
        $output = & $script:AdbExecutable @Arguments 2>&1
        $exitCode = $LASTEXITCODE
    }
    finally {
        $ErrorActionPreference = $previousPreference
    }

    if ($exitCode -ne 0) {
        throw "ADB завершился с кодом ${exitCode}:" + [Environment]::NewLine + ($output -join [Environment]::NewLine)
    }
    return ,$output
}

function Invoke-DevelopCall {
    param(
        [string]$Method,
        [string]$Argument
    )

    $arguments = @("shell", "content", "call", "--uri", $DevelopUri, "--method", $Method)
    if ($Argument) {
        $arguments += @("--arg", $Argument)
    }

    $result = Convert-DevelopResult (Invoke-Adb $arguments)
    if ($result.errorCode -and $result.errorCode -ne "") {
        throw "Android method '$Method' вернул errorCode=$($result.errorCode)"
    }
    return $result
}

function Get-WidgetConfig {
    param([object]$Snapshot)

    if (-not $Snapshot.configurationJson) {
        throw "На очках ещё нет конфигурации Widget Layout. Сначала запусти aix.cmd device и проверь Runtime."
    }

    if ($Snapshot.configurationJson -is [string]) {
        return ($Snapshot.configurationJson | ConvertFrom-Json)
    }
    return $Snapshot.configurationJson
}

Write-Host "Читаю текущую раскладку Rokid..."
$snapshot = Invoke-DevelopCall "widget-snapshot" ""
if ($snapshot.ok -ne $true -or $snapshot.ready -ne $true -or $snapshot.environment -ne "dev") {
    throw "Widget Runtime должен быть ready в Developer Mode. Ничего не изменено."
}
$config = Get-WidgetConfig $snapshot

if ([int]$config.totalColumnCount -ne 2 -or [int]$config.totalGridCount -lt 4) {
    throw "Ожидалась сетка 2 columns / минимум 4 cells. Получено: $($config.totalColumnCount) columns / $($config.totalGridCount) cells. Ничего не изменено."
}

$currentModules = @()
if ($config.permanentModules) { $currentModules += @($config.permanentModules) }
if ($config.overlayModules) { $currentModules += @($config.overlayModules) }

$expectedPaths = @($BridgePath, $WifiPath, $PingHistoryPath)
$unexpected = @($currentModules | Where-Object {
    $_.agentId -ne $AgentId -or $expectedPaths -notcontains $_.path
})
if ($unexpected.Count -gt 0) {
    $details = $unexpected | ForEach-Object { "$($_.agentId) -> $($_.path) at $($_.startIndex)" }
    throw "В раскладке есть посторонние виджеты. Скрипт остановлен, чтобы не затронуть их:" + [Environment]::NewLine + ($details -join [Environment]::NewLine)
}

$bridgeModule = [ordered]@{
    name = "custom_1"
    startIndex = 0
    columnSize = 2
    rowSize = 1
    agentId = $AgentId
    path = $BridgePath
}
$wifiModule = [ordered]@{
    name = "custom_2"
    startIndex = 2
    columnSize = 1
    rowSize = 1
    agentId = $AgentId
    path = $WifiPath
}
$pingHistoryModule = [ordered]@{
    name = "custom_3"
    startIndex = 3
    columnSize = 1
    rowSize = 1
    agentId = $AgentId
    path = $PingHistoryPath
}

$config.permanentModules = @($bridgeModule, $wifiModule, $pingHistoryModule)
$config.overlayModules = @()

$json = $config | ConvertTo-Json -Depth 30
$utf8NoBom = New-Object System.Text.UTF8Encoding($false)
[System.IO.File]::WriteAllText($TempConfig, $json + [Environment]::NewLine, $utf8NoBom)

try {
    Write-Host "Подготавливаю приёмник AIX..."
    $prepare = Invoke-DevelopCall "prepare" ""
    if ($prepare.ready -ne $true) {
        throw "prepare не подтвердил ready=true."
    }
    $inbox = [string]$prepare.inboxPath
    if ([string]::IsNullOrWhiteSpace($inbox)) {
        $inbox = "/sdcard/aiui/package/.staging/adb"
    }

    Write-Host "Передаю конфигурацию постоянных виджетов..."
    Invoke-Adb @("push", $TempConfig, ($inbox.TrimEnd("/") + "/widget-config.json")) | Out-Null

    Write-Host "Применяю раскладку..."
    $apply = Invoke-DevelopCall "widget-apply" ""
    if ($apply.ok -ne $true) {
        throw "widget-apply не подтвердил ok=true."
    }

    Write-Host "Проверяю итоговую раскладку..."
    $verifiedSnapshot = Invoke-DevelopCall "widget-snapshot" ""
    if ($verifiedSnapshot.ok -ne $true -or $verifiedSnapshot.ready -ne $true -or $verifiedSnapshot.environment -ne "dev") {
        throw "Повторное чтение раскладки не подтвердило готовый Widget Runtime в Developer Mode."
    }
    $verified = Get-WidgetConfig $verifiedSnapshot

    $permanent = @($verified.permanentModules)
    $bridgeOk = @($permanent | Where-Object { $_.agentId -eq $AgentId -and $_.path -eq $BridgePath -and [int]$_.startIndex -eq 0 -and [int]$_.columnSize -eq 2 -and [int]$_.rowSize -eq 1 }).Count -eq 1
    $wifiOk = @($permanent | Where-Object { $_.agentId -eq $AgentId -and $_.path -eq $WifiPath -and [int]$_.startIndex -eq 2 -and [int]$_.columnSize -eq 1 -and [int]$_.rowSize -eq 1 }).Count -eq 1
    $pingHistoryOk = @($permanent | Where-Object { $_.agentId -eq $AgentId -and $_.path -eq $PingHistoryPath -and [int]$_.startIndex -eq 3 -and [int]$_.columnSize -eq 1 -and [int]$_.rowSize -eq 1 }).Count -eq 1
    $overlayCount = @($verified.overlayModules).Count

    if (-not $bridgeOk -or -not $wifiOk -or -not $pingHistoryOk -or $overlayCount -ne 0) {
        throw "Проверка не пройдена: bridge-status=$bridgeOk; wifi-connection=$wifiOk; ping-history=$pingHistoryOk; dynamic placements=$overlayCount."
    }

    Write-Host ""
    Write-Host "ГОТОВО: три виджета находятся в Permanent Widgets."
    Write-Host "bridge-status : position 0, size 2x1"
    Write-Host "wifi-connection: position 2, size 1x1"
    Write-Host "ping-history   : position 3, size 1x1"
    Write-Host "Dynamic Widget Placements: 0"
    Write-Host "Проверь все три виджета на очках и выполни: aix.cmd device"
}
finally {
    Remove-Item $TempConfig -Force -ErrorAction SilentlyContinue
}

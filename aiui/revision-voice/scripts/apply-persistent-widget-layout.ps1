$ErrorActionPreference = "Stop"

$AgentId = "develop.rokid.agent.1ed8094566e1419186ef12da523676ba"
$BridgePath = "widgets/bridge-status/index"
$WifiPath = "widgets/wifi-connection/index"
$DevelopUri = "content://com.rokid.aiui.develop"
$TempConfig = Join-Path $env:TEMP "revision-persistent-widget-config.json"

function Convert-DevelopResult {
    param([object[]]$OutputLines)

    $raw = ($OutputLines | ForEach-Object { [string]$_ }) -join [Environment]::NewLine
    $trimmed = $raw.Trim()
    if ($trimmed.StartsWith("{")) {
        return ($trimmed | ConvertFrom-Json)
    }

    $match = [regex]::Match($raw, '(?s)result_data\s*=\s*(\{.*\})')
    if (-not $match.Success) {
        throw "Не удалось извлечь result_data из ответа Android:" + [Environment]::NewLine + $raw
    }
    return ($match.Groups[1].Value | ConvertFrom-Json)
}

function Invoke-Adb {
    param([string[]]$Arguments)

    $output = & adb @Arguments 2>&1
    if ($LASTEXITCODE -ne 0) {
        throw "ADB завершился с кодом $LASTEXITCODE:" + [Environment]::NewLine + ($output -join [Environment]::NewLine)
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
$config = Get-WidgetConfig $snapshot

if ([int]$config.totalColumnCount -ne 2 -or [int]$config.totalGridCount -lt 4) {
    throw "Ожидалась сетка 2 columns / минимум 4 cells. Получено: $($config.totalColumnCount) columns / $($config.totalGridCount) cells. Ничего не изменено."
}

$currentModules = @()
if ($config.permanentModules) { $currentModules += @($config.permanentModules) }
if ($config.overlayModules) { $currentModules += @($config.overlayModules) }

$expectedPaths = @($BridgePath, $WifiPath)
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

$config.permanentModules = @($bridgeModule, $wifiModule)
$config.overlayModules = @()

$json = $config | ConvertTo-Json -Depth 30
$utf8NoBom = New-Object System.Text.UTF8Encoding($false)
[System.IO.File]::WriteAllText($TempConfig, $json + [Environment]::NewLine, $utf8NoBom)

try {
    Write-Host "Подготавливаю приёмник AIX..."
    $prepare = Invoke-DevelopCall "prepare" ""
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
    $verified = Get-WidgetConfig $verifiedSnapshot

    $permanent = @($verified.permanentModules)
    $bridgeOk = @($permanent | Where-Object { $_.agentId -eq $AgentId -and $_.path -eq $BridgePath -and [int]$_.startIndex -eq 0 -and [int]$_.columnSize -eq 2 -and [int]$_.rowSize -eq 1 }).Count -eq 1
    $wifiOk = @($permanent | Where-Object { $_.agentId -eq $AgentId -and $_.path -eq $WifiPath -and [int]$_.startIndex -eq 2 -and [int]$_.columnSize -eq 1 -and [int]$_.rowSize -eq 1 }).Count -eq 1
    $overlayCount = @($verified.overlayModules).Count

    if (-not $bridgeOk -or -not $wifiOk -or $overlayCount -ne 0) {
        throw "Проверка не пройдена: bridge-status=$bridgeOk; wifi-connection=$wifiOk; dynamic placements=$overlayCount."
    }

    Write-Host ""
    Write-Host "ГОТОВО: оба виджета находятся в Permanent Widgets."
    Write-Host "bridge-status : position 0, size 2x1"
    Write-Host "wifi-connection: position 2, size 1x1"
    Write-Host "Dynamic Widget Placements: 0"
    Write-Host "Теперь проверь одновременно оба виджета на очках и выполни: aix.cmd device"
}
finally {
    Remove-Item $TempConfig -Force -ErrorAction SilentlyContinue
}

param(
    [Parameter(Mandatory = $true)]
    [string]$ExePath
)

$ErrorActionPreference = 'Stop'
$root = Join-Path $env:RUNNER_TEMP 'revision-agent-vnext-smoke'
$data = Join-Path $root 'data'
$sshData = Join-Path $root 'ssh'
New-Item -ItemType Directory -Path $data, $sshData -Force | Out-Null

$port = 47831
$stdout = Join-Path $root 'stdout.log'
$stderr = Join-Path $root 'stderr.log'
$env:REVISION_AGENT_PORT = [string]$port
$env:REVISION_AGENT_DISCOVERY_PORT = '0'
$env:REVISION_AGENT_DATA_DIR = $data
$env:REVISION_SSH_DATA_DIR = $sshData
$env:REVISION_AGENT_LOOPBACK_ONLY = 'true'
$process = $null

try {
    $process = Start-Process -FilePath $ExePath -PassThru -WindowStyle Hidden -RedirectStandardOutput $stdout -RedirectStandardError $stderr

    $ready = $false
    for ($i = 0; $i -lt 40; $i++) {
        if ($process.HasExited) { break }
        try {
            $null = Invoke-RestMethod -Uri "http://127.0.0.1:$port/v1/status" -TimeoutSec 2
            $ready = $true
            break
        }
        catch { Start-Sleep -Milliseconds 500 }
    }
    if (-not $ready) {
        $logs = if (Test-Path $stderr) { Get-Content $stderr -Raw } else { '' }
        throw ("Agent failed to start. " + $logs)
    }

    # Verify the single manager page exposes two isolated agent tabs.
    $managerPage = Invoke-WebRequest -Uri "http://127.0.0.1:$port/manager" -Method Get
    if ($managerPage.Content -notmatch 'windowsFrame' -or
        $managerPage.Content -notmatch 'sshFrame' -or
        $managerPage.Content -notmatch 'Windows Agent' -or
        $managerPage.Content -notmatch 'SSH Agent') {
        throw 'The manager page does not expose separate Windows Agent and SSH Agent tabs.'
    }
    $windowsPage = Invoke-WebRequest -Uri "http://127.0.0.1:$port/manager?content=1" -Method Get
    $sshPage = Invoke-WebRequest -Uri "http://127.0.0.1:$port/ssh-manager?content=1" -Method Get
    if ($windowsPage.Content -notmatch 'commandDevice' -or $windowsPage.Content -notmatch 'commandComment' -or
        $sshPage.Content -notmatch 'commandDevice' -or $sshPage.Content -notmatch 'commandComment' -or
        $sshPage.Content -notmatch 'scriptCommand') {
        throw 'A command editor is missing the device, comment, or PowerShell/CMD script field.'
    }

    $commands = @(
        @{
            id = 'vnext-smoke-app-id'
            name = 'Smoke app'
            phrase = 'smoke app'
            deviceName = 'Studio Local'
            comment = 'Main studio command'
            kind = 'app'
            target = 'C:\Program Files\AIMP\AIMP.exe'
            arguments = ''
            aliases = @()
        },
        @{
            id = 'vnext-smoke-global-media-id'
            name = 'Smoke global media'
            phrase = 'smoke global media'
            deviceName = 'Laptop'
            comment = 'Laptop media command'
            kind = 'media'
            target = 'C:\Program Files\AIMP\AIMP.exe'
            arguments = 'GLOBAL_PLAYPAUSE'
            aliases = @()
        },
        @{
            id = 'vnext-smoke-window-id'
            name = 'Smoke window focus'
            phrase = 'smoke window focus'
            kind = 'window'
            target = 'AIMP.exe'
            arguments = 'focus'
            aliases = @()
        }
    )

    $body = @{ commands = $commands } | ConvertTo-Json -Depth 8 -Compress
    $saved = Invoke-RestMethod -Uri "http://127.0.0.1:$port/v1/manager/commands" -Method Put -ContentType 'application/json' -Body $body
    if ($saved.count -ne 3 -or -not $saved.saved -or $saved.backupCreated) {
        throw 'First PUT response did not match the expected new catalog.'
    }

    $loadedResponse = Invoke-WebRequest -Uri "http://127.0.0.1:$port/v1/manager/commands" -Method Get
    $loadedDocument = [System.Text.Json.JsonDocument]::Parse($loadedResponse.Content)
    try {
        if ($loadedDocument.RootElement.ValueKind -ne [System.Text.Json.JsonValueKind]::Array) {
            throw 'GET did not return a JSON array.'
        }
        if ($loadedDocument.RootElement.GetArrayLength() -ne 3) {
            throw "Expected 3 commands after first save; got $($loadedDocument.RootElement.GetArrayLength())."
        }
        if ($loadedDocument.RootElement[1].GetProperty('id').GetString() -ne 'vnext-smoke-global-media-id') {
            throw 'Command ID was not preserved during save.'
        }
        if ($loadedDocument.RootElement[0].GetProperty('deviceName').GetString() -ne 'Studio Local' -or
            $loadedDocument.RootElement[1].GetProperty('deviceName').GetString() -ne 'Laptop' -or
            $loadedDocument.RootElement[0].GetProperty('comment').GetString() -ne 'Main studio command' -or
            $loadedDocument.RootElement[1].GetProperty('comment').GetString() -ne 'Laptop media command') {
            throw 'Windows command device binding was not preserved during save/refresh.'
        }
    }
    finally { $loadedDocument.Dispose() }

    $reduced = @($commands[0], $commands[1])
    $body2 = @{ commands = $reduced } | ConvertTo-Json -Depth 8 -Compress
    $saved2 = Invoke-RestMethod -Uri "http://127.0.0.1:$port/v1/manager/commands" -Method Put -ContentType 'application/json' -Body $body2
    if ($saved2.count -ne 2 -or -not $saved2.backupCreated) {
        throw 'Second save did not create a backup of the prior catalog.'
    }

    $backup = Get-ChildItem -LiteralPath $data -Filter 'commands.json.backup-*' -File |
        Sort-Object LastWriteTimeUtc -Descending | Select-Object -First 1
    if (-not $backup) { throw 'No previous catalog backup was created.' }
    $backupJson = Get-Content -LiteralPath $backup.FullName -Raw
    $backupDocument = [System.Text.Json.JsonDocument]::Parse($backupJson)
    try {
        if ($backupDocument.RootElement.ValueKind -ne [System.Text.Json.JsonValueKind]::Array -or
            $backupDocument.RootElement.GetArrayLength() -ne 3) {
            throw 'Backup should contain the previous 3 commands.'
        }
    }
    finally { $backupDocument.Dispose() }

    $invalid = @{ commands = @(@{
        name = 'Invalid'
        phrase = 'invalid smoke command'
        kind = 'unknown'
        target = ''
        arguments = ''
        aliases = @()
    }) } | ConvertTo-Json -Depth 8 -Compress
    $rejected = $false
    try {
        $null = Invoke-RestMethod -Uri "http://127.0.0.1:$port/v1/manager/commands" -Method Put -ContentType 'application/json' -Body $invalid
    }
    catch {
        $statusCode = 0
        if ($_.Exception.Response) { $statusCode = [int]$_.Exception.Response.StatusCode }
        if ($statusCode -eq 400) { $rejected = $true } else { throw }
    }
    if (-not $rejected) { throw 'Invalid catalog was not rejected with HTTP 400.' }

    $afterInvalidResponse = Invoke-WebRequest -Uri "http://127.0.0.1:$port/v1/manager/commands" -Method Get
    $afterInvalidDocument = [System.Text.Json.JsonDocument]::Parse($afterInvalidResponse.Content)
    try {
        if ($afterInvalidDocument.RootElement.ValueKind -ne [System.Text.Json.JsonValueKind]::Array -or
            $afterInvalidDocument.RootElement.GetArrayLength() -ne 2) {
            throw 'Rejected PUT changed the saved catalog.'
        }
    }
    finally { $afterInvalidDocument.Dispose() }

    # Verify Windows catalog recovery without overwriting the damaged source.
    Set-Content -LiteralPath (Join-Path $data 'commands.json') -Value '{ damaged' -Encoding UTF8
    $windowsRecovered = Invoke-WebRequest -Uri "http://127.0.0.1:$port/v1/manager/commands" -Method Get
    $windowsRecoveredDocument = [System.Text.Json.JsonDocument]::Parse($windowsRecovered.Content)
    try {
        if ($windowsRecoveredDocument.RootElement.ValueKind -ne [System.Text.Json.JsonValueKind]::Array -or
            $windowsRecoveredDocument.RootElement.GetArrayLength() -ne 3 -or
            $windowsRecoveredDocument.RootElement[0].GetProperty('deviceName').GetString() -ne 'Studio Local' -or
            $windowsRecoveredDocument.RootElement[0].GetProperty('comment').GetString() -ne 'Main studio command') {
            throw 'Windows catalog did not recover all command fields from its last valid backup.'
        }
    }
    finally { $windowsRecoveredDocument.Dispose() }
    if ((Get-Content -LiteralPath (Join-Path $data 'commands.json') -Raw) -notmatch 'damaged') {
        throw 'Windows recovery unexpectedly overwrote the damaged original catalog.'
    }

    # Verify Win SSH command catalog save/refresh and backup recovery.
    $sshCommands = @(
        @{
            id = 'vnext-ssh-smoke-1'; name = 'SSH smoke app'; phrase = 'ssh smoke app'; deviceName = 'Studio Local'; comment = 'SSH studio command'
            kind = 'app'; target = 'C:\Program Files\AIMP\AIMP.exe'; arguments = ''
            aliases = @(); shell = 'powershell'; command = ''
        },
        @{
            id = 'vnext-ssh-smoke-2'; name = 'SSH smoke script'; phrase = 'ssh smoke script'; deviceName = 'Laptop'; comment = 'SSH laptop script'
            kind = 'script'; target = ''; arguments = ''; aliases = @('ssh smoke alias')
            shell = 'powershell'; command = 'Write-Output smoke'
        }
    )
    $sshBody = @{ commands = $sshCommands } | ConvertTo-Json -Depth 8 -Compress
    $sshSaved = Invoke-RestMethod -Uri "http://127.0.0.1:$port/v1/ssh-manager/commands" -Method Put -ContentType 'application/json' -Body $sshBody
    if ($sshSaved.count -ne 2 -or -not $sshSaved.saved) { throw 'SSH catalog PUT did not confirm both commands.' }

    $sshLoaded = Invoke-WebRequest -Uri "http://127.0.0.1:$port/v1/ssh-manager/commands" -Method Get
    $sshDocument = [System.Text.Json.JsonDocument]::Parse($sshLoaded.Content)
    try {
        if ($sshDocument.RootElement.ValueKind -ne [System.Text.Json.JsonValueKind]::Array -or
            $sshDocument.RootElement.GetArrayLength() -ne 2 -or
            $sshDocument.RootElement[1].GetProperty('phrase').GetString() -ne 'ssh smoke script' -or
            $sshDocument.RootElement[0].GetProperty('deviceName').GetString() -ne 'Studio Local' -or
            $sshDocument.RootElement[1].GetProperty('deviceName').GetString() -ne 'Laptop' -or
            $sshDocument.RootElement[0].GetProperty('comment').GetString() -ne 'SSH studio command' -or
            $sshDocument.RootElement[1].GetProperty('comment').GetString() -ne 'SSH laptop script') {
            throw 'SSH catalog did not survive save and refresh.'
        }
    }
    finally { $sshDocument.Dispose() }

    $sshReduced = @{ commands = @($sshCommands[0]) } | ConvertTo-Json -Depth 8 -Compress
    $sshSaved2 = Invoke-RestMethod -Uri "http://127.0.0.1:$port/v1/ssh-manager/commands" -Method Put -ContentType 'application/json' -Body $sshReduced
    if ($sshSaved2.count -ne 1) { throw 'SSH catalog second save failed.' }
    $sshBackup = Get-ChildItem -LiteralPath $sshData -Filter 'commands.json.backup-*' -File |
        Sort-Object LastWriteTimeUtc -Descending | Select-Object -First 1
    if (-not $sshBackup) { throw 'SSH catalog did not create a backup.' }

    Set-Content -LiteralPath (Join-Path $sshData 'commands.json') -Value '{ damaged' -Encoding UTF8
    $sshRecovered = Invoke-WebRequest -Uri "http://127.0.0.1:$port/v1/ssh-manager/commands" -Method Get
    $sshRecoveredDocument = [System.Text.Json.JsonDocument]::Parse($sshRecovered.Content)
    try {
        if ($sshRecoveredDocument.RootElement.ValueKind -ne [System.Text.Json.JsonValueKind]::Array -or
            $sshRecoveredDocument.RootElement.GetArrayLength() -ne 2) {
            throw 'SSH catalog did not recover the last valid backup.'
        }
    }
    finally { $sshRecoveredDocument.Dispose() }

    if ((Test-Path (Join-Path $sshData 'commands.json')) -and
        ((Get-Content -LiteralPath (Join-Path $sshData 'commands.json') -Raw) -notmatch 'damaged')) {
        throw 'Recovery unexpectedly overwrote the damaged original catalog.'
    }

    Write-Host 'PASS: Windows and SSH catalog save/refresh, backups, recovery, and invalid-write safety.' -ForegroundColor Green
}
finally {
    if ($process -and -not $process.HasExited) {
        Stop-Process -Id $process.Id -Force -ErrorAction SilentlyContinue
        Wait-Process -Id $process.Id -Timeout 10 -ErrorAction SilentlyContinue
    }
    foreach ($name in @(
        'REVISION_AGENT_PORT',
        'REVISION_AGENT_DISCOVERY_PORT',
        'REVISION_AGENT_DATA_DIR',
        'REVISION_SSH_DATA_DIR',
        'REVISION_AGENT_LOOPBACK_ONLY'
    )) {
        Remove-Item "Env:$name" -ErrorAction SilentlyContinue
    }
}

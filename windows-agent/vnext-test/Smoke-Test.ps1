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

    # The SSH system-action endpoint requires the same paired-device HMAC as
    # the regular Windows command API. An unsigned request must be rejected.
    $systemActionRejected = $false
    try {
        $null = Invoke-RestMethod -Uri "http://127.0.0.1:$port/v1/ssh-manager/system-action" -Method Post -ContentType 'application/json' -Body '{"action":"shutdown"}'
    }
    catch {
        $statusCode = 0
        if ($_.Exception.Response) {
            try { $statusCode = [int]$_.Exception.Response.StatusCode } catch { }
        }
        $errorBody = [string]$_.ErrorDetails.Message
        if ($statusCode -eq 401 -or $errorBody -match '"error"\s*:\s*"not_paired"') {
            $systemActionRejected = $true
        } else { throw }
    }
    if (-not $systemActionRejected) {
        throw 'SSH system-action endpoint accepted an unsigned request.'
    }

    $commands = @(
        @{
            id = 'vnext-smoke-app-id'
            name = 'Smoke app'
            phrase = 'smoke app'
            kind = 'app'
            target = 'C:\Program Files\AIMP\AIMP.exe'
            arguments = ''
            aliases = @()
        },
        @{
            id = 'vnext-smoke-global-media-id'
            name = 'Smoke global media'
            phrase = 'smoke global media'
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

    # Exercise the SSH Agent catalog independently from the Windows Agent catalog.
    $sshCommands = @(
        @{
            id = 'vnext-smoke-ssh-id'
            name = 'SSH persistence smoke'
            phrase = 'ssh persistence smoke'
            kind = 'script'
            target = ''
            arguments = ''
            aliases = @('sshsmoke')
            shell = 'powershell'
            command = 'Write-Output "ssh persistence smoke"'
        },
        @{
            id = 'vnext-smoke-ssh-window-id'
            name = 'SSH window focus smoke'
            phrase = 'ssh window focus smoke'
            kind = 'window'
            target = 'AIMP'
            arguments = 'focus'
            aliases = @()
            shell = 'powershell'
            command = ''
        },
        @{
            id = 'vnext-smoke-ssh-legacy-empty-script-id'
            name = 'SSH legacy empty script smoke'
            phrase = 'ssh legacy empty script smoke'
            kind = 'script'
            target = ''
            arguments = ''
            aliases = @()
            shell = 'powershell'
            command = ''
        }
    )
    $sshBody = @{ commands = $sshCommands } | ConvertTo-Json -Depth 8 -Compress
    $sshSaved = Invoke-RestMethod -Uri "http://127.0.0.1:$port/v1/ssh-manager/commands" -Method Put -ContentType 'application/json' -Body $sshBody
    if ($sshSaved.count -ne 3 -or -not $sshSaved.saved) {
        throw 'SSH catalog PUT did not confirm the new command.'
    }

    $sshLoaded = Invoke-RestMethod -Uri "http://127.0.0.1:$port/v1/ssh-manager/commands" -Method Get
    if ($sshLoaded.Count -ne 3 -or $sshLoaded[0].id -ne 'vnext-smoke-ssh-id' -or
        $sshLoaded[0].phrase -ne 'ssh persistence smoke' -or
        $sshLoaded[0].command -ne 'Write-Output "ssh persistence smoke"' -or
        $sshLoaded[0].aliases.Count -ne 1 -or $sshLoaded[0].aliases[0] -ne 'sshsmoke' -or
        $sshLoaded[1].id -ne 'vnext-smoke-ssh-window-id' -or $sshLoaded[1].kind -ne 'window' -or
        $sshLoaded[2].id -ne 'vnext-smoke-ssh-legacy-empty-script-id' -or $sshLoaded[2].kind -ne 'script' -or
        $sshLoaded[2].command -ne '') {
        throw 'SSH catalog did not preserve script, window, and legacy empty-script commands after save and reload.'
    }

    $sshCatalogPath = Join-Path $sshData 'commands.json'
    $validSshCatalog = Get-Content -LiteralPath $sshCatalogPath -Raw
    Set-Content -LiteralPath $sshCatalogPath -Value '{ invalid json' -Encoding UTF8
    $corruptReadRejected = $false
    try {
        $null = Invoke-RestMethod -Uri "http://127.0.0.1:$port/v1/ssh-manager/commands" -Method Get
    }
    catch {
        $statusCode = 0
        if ($_.Exception.Response) { $statusCode = [int]$_.Exception.Response.StatusCode }
        if ($statusCode -eq 500) { $corruptReadRejected = $true } else { throw }
    }
    finally {
        Set-Content -LiteralPath $sshCatalogPath -Value $validSshCatalog -Encoding UTF8
    }
    if (-not $corruptReadRejected) {
        throw 'Malformed SSH catalog was silently returned as an empty list instead of an explicit read error.'
    }

    $sshAfterRestore = Invoke-RestMethod -Uri "http://127.0.0.1:$port/v1/ssh-manager/commands" -Method Get
    if ($sshAfterRestore.Count -ne 3 -or $sshAfterRestore[0].id -ne 'vnext-smoke-ssh-id') {
        throw 'SSH catalog did not recover after restoring its original test file.'
    }

    Write-Host 'PASS: HTTP startup, Windows catalog safety, SSH save/reload for script/window/legacy-empty-script commands, explicit malformed-catalog errors, and SSH system-action HMAC enforcement.' -ForegroundColor Green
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

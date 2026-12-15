# Run elevated on STUDIO PC. This installs an independent SSH executor; it does not replace Windows Agent.
$ErrorActionPreference = 'Stop'
$installDir = Join-Path $env:ProgramFiles 'REVision SSH Agent'
$dataDir = Join-Path $env:ProgramData 'WinSshAgent'
$legacyDataDir = Join-Path $env:ProgramData 'REVisionSshAgent'
New-Item -ItemType Directory -Force -Path $installDir, $dataDir | Out-Null

$installUser = [System.Security.Principal.WindowsIdentity]::GetCurrent().Name
& icacls.exe $dataDir /inheritance:r /grant:r '*S-1-5-18:(OI)(CI)F' '*S-1-5-32-544:(OI)(CI)F' "$($installUser):(OI)(CI)M" | Out-Null
if ($LASTEXITCODE -ne 0) { throw 'Could not set permissions on the SSH command catalog.' }

$catalogPath = Join-Path $dataDir 'commands.json'
$legacyCatalog = Join-Path $legacyDataDir 'commands.json'

function Get-CatalogValue($Item, [string[]]$Names, $Default = '') {
    foreach ($name in $Names) {
        $property = $Item.PSObject.Properties[$name]
        if ($null -ne $property -and $null -ne $property.Value) { return $property.Value }
    }
    return $Default
}

function Add-CatalogRows($Node, [System.Collections.Generic.List[object]]$Rows) {
    if ($null -eq $Node) { return }

    # ConvertFrom-Json in Windows PowerShell 5.1 can expose nested serialized
    # arrays through the array's SyncRoot property. Avoid pipeline output here:
    # PowerShell automatically enumerates arrays and can collapse nested rows.
    if ($Node -is [System.Array] -or $Node -is [System.Collections.IList]) {
        foreach ($entry in $Node) { Add-CatalogRows -Node $entry -Rows $Rows }
        return
    }

    if ($Node -isnot [System.Management.Automation.PSCustomObject]) { return }

    $name = [string](Get-CatalogValue $Node @('name', 'Name') '')
    $phrase = [string](Get-CatalogValue $Node @('phrase', 'Phrase') '')
    if (-not [string]::IsNullOrWhiteSpace($name) -and -not [string]::IsNullOrWhiteSpace($phrase)) {
        [void]$Rows.Add($Node)
    }

    foreach ($wrapperName in @('commands', 'Commands', 'SyncRoot')) {
        $wrapper = $Node.PSObject.Properties[$wrapperName]
        if ($null -ne $wrapper -and $null -ne $wrapper.Value) {
            Add-CatalogRows -Node $wrapper.Value -Rows $Rows
        }
    }
}

function Read-CatalogEntries([string]$Path) {
    if (-not (Test-Path -LiteralPath $Path)) { return @() }
    $raw = [System.IO.File]::ReadAllText($Path, [System.Text.Encoding]::UTF8)
    if ([string]::IsNullOrWhiteSpace($raw)) { return @() }
    $parsed = ConvertFrom-Json -InputObject $raw -ErrorAction Stop
    $rows = New-Object 'System.Collections.Generic.List[object]'
    Add-CatalogRows -Node $parsed -Rows $rows
    $entries = @()
    foreach ($row in $rows) {
        $name = [string](Get-CatalogValue $row @('name', 'Name') '')
        $phrase = [string](Get-CatalogValue $row @('phrase', 'Phrase') '')
        if ([string]::IsNullOrWhiteSpace($name) -or [string]::IsNullOrWhiteSpace($phrase)) {
            throw "Catalog entry in '$Path' has no name or voice phrase. Original files were preserved."
        }

        $kind = ([string](Get-CatalogValue $row @('kind', 'Kind') '')).ToLowerInvariant()
        if ([string]::IsNullOrWhiteSpace($kind)) {
            $action = ([string](Get-CatalogValue $row @('action', 'Action') '')).ToLowerInvariant()
            switch ($action) {
                'launch' { $kind = 'app' }
                'close' { $kind = 'close' }
                'restart' { $kind = 'restart' }
                'bat' { $kind = 'bat' }
                'media' { $kind = 'media' }
                'hotkey' { $kind = 'hotkey' }
                'window' { $kind = 'window' }
                'script' { $kind = 'script' }
                default { throw "Unsupported legacy action '$action' for command '$name'. Original files were preserved." }
            }
        }

        $target = [string](Get-CatalogValue $row @('target', 'Target') '')
        if ([string]::IsNullOrWhiteSpace($target)) {
            $target = [string](Get-CatalogValue $row @('executable', 'Executable', 'processName', 'ProcessName') '')
        }
        $aliasesValue = Get-CatalogValue $row @('aliases', 'Aliases') @()
        $aliases = @()
        if ($aliasesValue -is [System.Array]) { $aliases = @($aliasesValue | ForEach-Object { [string]$_ } | Where-Object { -not [string]::IsNullOrWhiteSpace($_) }) }
        elseif ($aliasesValue -is [string] -and -not [string]::IsNullOrWhiteSpace($aliasesValue)) { $aliases = @($aliasesValue) }

        $entry = [ordered]@{
            id = [string](Get-CatalogValue $row @('id', 'Id') ([guid]::NewGuid().ToString('N')))
            name = $name
            phrase = $phrase
            kind = $kind
            target = $target
            arguments = [string](Get-CatalogValue $row @('arguments', 'Arguments') '')
            aliases = @($aliases)
            shell = [string](Get-CatalogValue $row @('shell', 'Shell') 'powershell')
            command = [string](Get-CatalogValue $row @('command', 'Command') '')
            workingDirectory = [string](Get-CatalogValue $row @('workingDirectory', 'WorkingDirectory') '')
        }
        $entries += [pscustomobject]$entry
    }
    return $entries
}

$canonicalHasData = (Test-Path -LiteralPath $catalogPath) -and ((Get-Item -LiteralPath $catalogPath).Length -gt 0)
$legacyHasData = (Test-Path -LiteralPath $legacyCatalog) -and ((Get-Item -LiteralPath $legacyCatalog).Length -gt 0)
if ($legacyHasData) {
    # Read and validate both sources before changing either one.
    $canonicalEntries = @(Read-CatalogEntries $catalogPath)
    $legacyEntries = @(Read-CatalogEntries $legacyCatalog)
    $merged = @()
    $seen = @{}
    $allEntries = @($canonicalEntries) + @($legacyEntries)
    foreach ($entry in $allEntries) {
        $fingerprintSource = @($entry.name, $entry.phrase, $entry.kind, $entry.target, $entry.arguments, $entry.shell, $entry.command, $entry.workingDirectory, (@($entry.aliases) -join '|')) -join [char]31
        $bytes = [System.Text.Encoding]::UTF8.GetBytes($fingerprintSource)
        $fingerprint = [Convert]::ToBase64String([System.Security.Cryptography.SHA256]::Create().ComputeHash($bytes))
        if (-not $seen.ContainsKey($fingerprint)) {
            $seen[$fingerprint] = $true
            $merged += $entry
        }
    }

    $timestamp = Get-Date -Format 'yyyyMMdd-HHmmss-fff'
    if ($canonicalHasData) {
        Copy-Item -LiteralPath $catalogPath -Destination ($catalogPath + '.pre-merge-' + $timestamp) -ErrorAction Stop
    }
    Copy-Item -LiteralPath $legacyCatalog -Destination ($legacyCatalog + '.pre-merge-' + $timestamp) -ErrorAction Stop

    $json = ConvertTo-Json -InputObject @($merged) -Depth 12
    $temporaryPath = $catalogPath + '.' + [guid]::NewGuid().ToString('N') + '.tmp'
    [System.IO.File]::WriteAllText($temporaryPath, $json, (New-Object System.Text.UTF8Encoding($false)))
    try {
        $verified = @(Read-CatalogEntries $temporaryPath)
        if ($verified.Count -ne $merged.Count) {
            throw 'Merged SSH catalog verification failed. Original catalog files were preserved.'
        }
        Move-Item -LiteralPath $temporaryPath -Destination $catalogPath -Force -ErrorAction Stop
    } finally {
        if (Test-Path -LiteralPath $temporaryPath) { Remove-Item -LiteralPath $temporaryPath -Force -ErrorAction SilentlyContinue }
    }
    Write-Host "Merged SSH catalogs: $($canonicalEntries.Count) canonical + $($legacyEntries.Count) legacy -> $($merged.Count) unique commands. Backups were created; the legacy source was preserved." -ForegroundColor Green
} elseif (-not $canonicalHasData) {
    Write-Host 'No existing SSH command catalog was found. A new empty catalog will be created when the manager saves its first command.' -ForegroundColor Yellow
}

$managerSource = Join-Path $PSScriptRoot 'Revision.SshAgent.exe'
$serviceSource = Join-Path $PSScriptRoot 'Revision.SshAgent.Service.exe'
$runnerSource = Join-Path $PSScriptRoot 'run-ssh-command.ps1'
foreach ($path in @($managerSource, $serviceSource, $runnerSource)) {
    if (-not (Test-Path -LiteralPath $path)) { throw "Required SSH Agent payload is missing: $path" }
}

$serviceName = 'REVisionSshAgent'
$existingService = Get-Service -Name $serviceName -ErrorAction SilentlyContinue
if ($existingService -and $existingService.Status -ne 'Stopped') {
    Stop-Service -Name $serviceName -Force
    (Get-Service -Name $serviceName).WaitForStatus('Stopped', [TimeSpan]::FromSeconds(20))
}

Copy-Item -LiteralPath $managerSource -Destination (Join-Path $installDir 'Revision.SshAgent.exe') -Force
Copy-Item -LiteralPath $serviceSource -Destination (Join-Path $installDir 'Revision.SshAgent.Service.exe') -Force
Copy-Item -LiteralPath $runnerSource -Destination (Join-Path $installDir 'run-ssh-command.ps1') -Force

$tokenPath = Join-Path $dataDir 'service.token'
if (-not (Test-Path -LiteralPath $tokenPath)) {
    $bytes = New-Object byte[] 48
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    try { $rng.GetBytes($bytes) } finally { $rng.Dispose() }
    [System.IO.File]::WriteAllText($tokenPath, [Convert]::ToBase64String($bytes), [System.Text.Encoding]::ASCII)
}
& icacls.exe $tokenPath /inheritance:r /grant:r '*S-1-5-18:F' '*S-1-5-32-544:F' "$($installUser):R" | Out-Null
if ($LASTEXITCODE -ne 0) { throw 'Could not protect the SSH service token.' }

$serviceExe = Join-Path $installDir 'Revision.SshAgent.Service.exe'
$quotedServiceExe = '"' + $serviceExe + '"'
if (-not $existingService) {
    New-Service -Name $serviceName -BinaryPathName $quotedServiceExe -DisplayName 'RE:Vision SSH Agent' -Description 'Independent SSH command executor for RE:Vision' -StartupType Automatic | Out-Null
} else {
    & sc.exe config $serviceName binPath= $quotedServiceExe start= auto | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Could not update the RE:Vision SSH Agent service executable path.' }
    Set-Service -Name $serviceName -StartupType Automatic
}
Start-Service -Name $serviceName
(Get-Service -Name $serviceName).WaitForStatus('Running', [TimeSpan]::FromSeconds(20))

$startMenu = Join-Path $env:ProgramData 'Microsoft\Windows\Start Menu\Programs'
$shortcutPath = Join-Path $startMenu 'RE-Vision SSH Agent.lnk'
$wsh = New-Object -ComObject WScript.Shell
$shortcut = $wsh.CreateShortcut($shortcutPath)
$shortcut.TargetPath = Join-Path $installDir 'Revision.SshAgent.exe'
$shortcut.WorkingDirectory = $installDir
$shortcut.Description = 'Full RE:Vision SSH command manager'
$shortcut.Arguments = ''
$shortcut.Save()

$legacyShortcutPath = Join-Path $startMenu 'RE-Vision SSH Legacy Editor.lnk'
$legacyShortcut = $wsh.CreateShortcut($legacyShortcutPath)
$legacyShortcut.TargetPath = Join-Path $installDir 'Revision.SshAgent.exe'
$legacyShortcut.Arguments = '--legacy-manager'
$legacyShortcut.WorkingDirectory = $installDir
$legacyShortcut.Description = 'Legacy SSH editor for basic commands only'
$legacyShortcut.Save()

$webShortcutPath = Join-Path $startMenu 'RE-Vision SSH Commands.url'
@('[InternetShortcut]', 'URL=http://127.0.0.1:47831/ssh-manager') |
    Set-Content -LiteralPath $webShortcutPath -Encoding ASCII

$health = $null
for ($attempt = 0; $attempt -lt 10 -and $null -eq $health; $attempt++) {
    try {
        $health = Invoke-RestMethod -Uri 'http://127.0.0.1:47831/v1/ssh-manager/commands' -Method Get -TimeoutSec 3
    } catch {
        if ($attempt -eq 9) { throw 'RE:Vision SSH Agent service did not become ready on 127.0.0.1:47831.' }
        Start-Sleep -Seconds 1
    }
}
Write-Host 'RE:Vision SSH Agent service installed and responding.' -ForegroundColor Green
Write-Host "Service: $serviceName"
Write-Host "Service API: http://127.0.0.1:47831"
Write-Host "Command catalog: $catalogPath"
Write-Host "Loaded SSH commands: $($health.Count)"
Write-Warning 'Windows Agent remains installed for pairing/discovery, but SSH command execution is now handled by the independent RE:Vision SSH Agent service.'
Write-Warning 'Voice execution requires Windows OpenSSH Server and the RE:Vision public key in authorized_keys for the configured SSH user.'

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
$catalogHasData = (Test-Path -LiteralPath $catalogPath) -and ((Get-Item -LiteralPath $catalogPath).Length -gt 0)
$legacyHasData = (Test-Path -LiteralPath $legacyCatalog) -and ((Get-Item -LiteralPath $legacyCatalog).Length -gt 0)
if (-not $catalogHasData -and $legacyHasData) {
    if (Test-Path -LiteralPath $catalogPath) {
        $emptyBackup = $catalogPath + '.empty-backup-' + (Get-Date -Format 'yyyyMMdd-HHmmss')
        Copy-Item -LiteralPath $catalogPath -Destination $emptyBackup
    }
    Copy-Item -LiteralPath $legacyCatalog -Destination $catalogPath -Force
    Write-Host 'Imported the legacy REVisionSshAgent catalog into canonical WinSshAgent; the original file was preserved.' -ForegroundColor Green
} elseif ($catalogHasData -and $legacyHasData) {
    Write-Warning 'Both canonical WinSshAgent and legacy REVisionSshAgent catalogs contain data. Canonical WinSshAgent was preserved; legacy data was not overwritten.'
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

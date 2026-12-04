# RE:Vision Windows Agent vNext installer.
# Updates only the Windows Agent executable/service. It never reads, copies, edits,
# migrates, ACL-modifies, or deletes WinSshAgent/REVisionSshAgent data.
param(
    [Parameter(Mandatory = $true)]
    [string]$PayloadPath
)

$ErrorActionPreference = 'Stop'
$diagnosticLog = Join-Path (Join-Path $env:ProgramData 'RevisionWindowsAgent\updates') 'Install-VNext-diagnostic.log'
$serviceName = 'REVisionWindowsAgent'
$displayName = 'RE:Vision Windows Agent'
$installDir = Join-Path $env:ProgramFiles 'REVision Windows Agent'
$installedExe = Join-Path $installDir 'Revision.WindowsAgent.exe'
$dataDir = Join-Path $env:ProgramData 'RevisionWindowsAgent'
$rollbackDir = Join-Path $dataDir 'updates'
$timestamp = Get-Date -Format 'yyyyMMdd-HHmmss'
$backupExe = Join-Path $rollbackDir "Revision.WindowsAgent.exe.before-vnext-$timestamp"
$stageExe = Join-Path $installDir "Revision.WindowsAgent.exe.new"
Write-Host "Diagnostic log: $diagnosticLog"
Write-Host "Payload: $PayloadPath"
Write-Host "Expected installed EXE: $installedExe"
Write-Host "Expected rollback directory: $rollbackDir"

$identity = [Security.Principal.WindowsIdentity]::GetCurrent()
$principal = New-Object Security.Principal.WindowsPrincipal($identity)
if (-not $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
    throw 'Run the installer as Administrator.'
}
if (-not (Test-Path -LiteralPath $PayloadPath -PathType Leaf)) {
    throw "New agent payload not found: $PayloadPath"
}

$existingService = Get-CimInstance Win32_Service -Filter "Name='$serviceName'" -ErrorAction SilentlyContinue
if ($existingService) {
    Write-Host "Existing service PathName: [$($existingService.PathName)]"
    $servicePath = [Environment]::ExpandEnvironmentVariables($existingService.PathName).Trim()
    $normalizedServicePath = $servicePath.Trim('"')
    Write-Host "Normalized service path: [$normalizedServicePath]"
    Write-Host "Expected service path: [$([IO.Path]::GetFullPath($installedExe))]"
    if ($normalizedServicePath -ine [IO.Path]::GetFullPath($installedExe)) {
        throw "Service $serviceName points to a different EXE: $servicePath. Installation cancelled to avoid replacing an unknown service."
    }
    if (-not (Test-Path -LiteralPath $installedExe -PathType Leaf)) {
        throw "Service exists, but installed EXE was not found: $installedExe. Automatic replacement cancelled."
    }
}

New-Item -ItemType Directory -Path $installDir, $rollbackDir -Force | Out-Null
Write-Host "Rollback directory ready: $(Test-Path -LiteralPath $rollbackDir)"
$payloadHash = (Get-FileHash -LiteralPath $PayloadPath -Algorithm SHA256).Hash
$serviceWasRunning = $false
$serviceCreated = $false
$oldExeBackedUp = $false
$newExePlaced = $false

try {
    if ($existingService) {
        $svc = Get-Service -Name $serviceName
        $serviceWasRunning = $svc.Status -eq 'Running'
        if ($svc.Status -ne 'Stopped') {
            Stop-Service -Name $serviceName -Force
            $deadline = (Get-Date).AddSeconds(45)
            do {
                Start-Sleep -Milliseconds 400
                $svc = Get-Service -Name $serviceName
            } while ($svc.Status -ne 'Stopped' -and (Get-Date) -lt $deadline)
            if ($svc.Status -ne 'Stopped') { throw "Could not stop service $serviceName. Files were not replaced." }
        }
        $oldPid = [int]$existingService.ProcessId
        if ($oldPid -gt 0 -and (Get-Process -Id $oldPid -ErrorAction SilentlyContinue)) {
            Wait-Process -Id $oldPid -Timeout 20 -ErrorAction Stop
        }
    }

    if (Test-Path -LiteralPath $installedExe) {
        Copy-Item -LiteralPath $installedExe -Destination $backupExe -ErrorAction Stop
        $oldExeBackedUp = $true
        Write-Host "Previous EXE backed up: $backupExe"
    }

    if (Test-Path -LiteralPath $stageExe) { Remove-Item -LiteralPath $stageExe -Force }
    Copy-Item -LiteralPath $PayloadPath -Destination $stageExe
    $stagedHash = (Get-FileHash -LiteralPath $stageExe -Algorithm SHA256).Hash
    if ($stagedHash -ne $payloadHash) { throw 'New EXE hash mismatch. Installation cancelled.' }

    if (Test-Path -LiteralPath $installedExe) {
        # The previous EXE is already preserved in $backupExe. File.Replace with a
        # null backup path is rejected by .NET Framework on Windows PowerShell 5.1.
        # Move the staged binary into place while the service is stopped; the catch
        # block restores $backupExe if this operation or service startup fails.
        Remove-Item -LiteralPath $installedExe -Force -ErrorAction Stop
        Move-Item -LiteralPath $stageExe -Destination $installedExe -ErrorAction Stop
    } else {
        Move-Item -LiteralPath $stageExe -Destination $installedExe -ErrorAction Stop
    }
    $newExePlaced = $true

    if (-not $existingService) {
        $binPath = '"' + $installedExe + '"'
        & sc.exe create $serviceName binPath= $binPath start= auto DisplayName= $displayName | Out-Null
        if ($LASTEXITCODE -ne 0) { throw "Could not create Windows Agent service (sc.exe $LASTEXITCODE)." }
        $serviceCreated = $true
        & sc.exe description $serviceName 'RE:Vision Windows Agent' | Out-Null
    }

    Start-Service -Name $serviceName
    $deadline = (Get-Date).AddSeconds(25)
    do {
        Start-Sleep -Milliseconds 500
        $status = (Get-Service -Name $serviceName).Status
    } while ($status -ne 'Running' -and (Get-Date) -lt $deadline)
    if ($status -ne 'Running') { throw "Service did not reach Running state (status: $status)." }

    # Add only missing agent firewall rules; existing rules are not modified.
    if (-not (Get-NetFirewallRule -DisplayName 'RE:Vision Windows Agent (Private LAN)' -ErrorAction SilentlyContinue)) {
        New-NetFirewallRule -DisplayName 'RE:Vision Windows Agent (Private LAN)' -Direction Inbound -Action Allow -Protocol TCP -LocalPort 47821 -Profile Private -Service $serviceName | Out-Null
    }
    if (-not (Get-NetFirewallRule -DisplayName 'RE:Vision LAN Discovery (Private LAN)' -ErrorAction SilentlyContinue)) {
        New-NetFirewallRule -DisplayName 'RE:Vision LAN Discovery (Private LAN)' -Direction Inbound -Action Allow -Protocol UDP -LocalPort 47822 -Profile Private -Service $serviceName | Out-Null
    }

    Write-Host 'RE:Vision Windows Agent vNext installed.' -ForegroundColor Green
    Write-Host "Service: $serviceName"
    Write-Host "Manager: http://127.0.0.1:47821/manager"
    if ($oldExeBackedUp) { Write-Host "Previous EXE backup: $backupExe" }
    Write-Host 'Command catalog, pairing/config, SSH Agent, SSH keys, and SSH directories were not modified.'
}
catch {
    $failure = $_
    try {
        if ($serviceCreated) {
            Stop-Service -Name $serviceName -Force -ErrorAction SilentlyContinue
            & sc.exe delete $serviceName | Out-Null
        } elseif ($existingService -and (Get-Service -Name $serviceName -ErrorAction SilentlyContinue)) {
            Stop-Service -Name $serviceName -Force -ErrorAction SilentlyContinue
        }

        if ($newExePlaced -and $oldExeBackedUp -and (Test-Path -LiteralPath $backupExe)) {
            Copy-Item -LiteralPath $backupExe -Destination $installedExe -Force
        } elseif ($newExePlaced -and -not $oldExeBackedUp -and (Test-Path -LiteralPath $installedExe)) {
            Remove-Item -LiteralPath $installedExe -Force
        }

        if ($existingService -and $serviceWasRunning) {
            Start-Service -Name $serviceName -ErrorAction SilentlyContinue
        }
    } catch {
        Write-Warning "Automatic rollback needs attention: $($_.Exception.Message)"
    }
    throw "Installation did not complete; rollback was attempted. Reason: $($failure.Exception.Message)"
}
finally {
    if (Test-Path -LiteralPath $stageExe) {
        Remove-Item -LiteralPath $stageExe -Force -ErrorAction SilentlyContinue
    }
}

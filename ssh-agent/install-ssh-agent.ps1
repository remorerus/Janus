# Installs the SSH command editor only. Windows Agent owns command storage and execution.
# This script intentionally does not touch services, pairing, SSH keys, or any command catalogs.
$ErrorActionPreference = 'Stop'
$installDir = Join-Path $env:ProgramFiles 'REVision SSH Agent'
$exe = Join-Path $PSScriptRoot 'Revision.SshAgent.exe'
$runner = Join-Path $PSScriptRoot 'run-ssh-command.ps1'
if (-not (Test-Path -LiteralPath $exe -PathType Leaf)) { throw "SSH Agent executable not found: $exe" }
if (-not (Test-Path -LiteralPath $runner -PathType Leaf)) { throw "SSH command runner not found: $runner" }

New-Item -ItemType Directory -Force -Path $installDir | Out-Null
Copy-Item -LiteralPath $exe -Destination (Join-Path $installDir 'Revision.SshAgent.exe') -Force
Copy-Item -LiteralPath $runner -Destination (Join-Path $installDir 'run-ssh-command.ps1') -Force

$startMenu = Join-Path $env:ProgramData 'Microsoft\Windows\Start Menu\Programs'
New-Item -ItemType Directory -Force -Path $startMenu | Out-Null
$shortcutPath = Join-Path $startMenu 'RE-Vision SSH Agent.lnk'
$wsh = New-Object -ComObject WScript.Shell
$shortcut = $wsh.CreateShortcut($shortcutPath)
$shortcut.TargetPath = Join-Path $installDir 'Revision.SshAgent.exe'
$shortcut.WorkingDirectory = $installDir
$shortcut.Description = 'RE:Vision SSH command manager (Windows Agent API)'
$shortcut.Save()

Write-Host 'RE:Vision SSH command manager installed.' -ForegroundColor Green
Write-Host "Application: $(Join-Path $installDir 'Revision.SshAgent.exe')"
Write-Host "Shortcut: $shortcutPath"
Write-Host 'Command catalog remains in %ProgramData%\WinSshAgent\commands.json and is managed by Windows Agent.'
Write-Host 'No Windows Agent files, service, pairing data, SSH keys, or existing catalogs were modified by this script.'

param([switch]$PurgeData)
$ErrorActionPreference = 'Stop'
$serviceName = 'REVisionSshAgent'
$service = Get-Service -Name $serviceName -ErrorAction SilentlyContinue
if ($service) {
    if ($service.Status -ne 'Stopped') {
        Stop-Service -Name $serviceName -Force
        (Get-Service -Name $serviceName).WaitForStatus('Stopped', [TimeSpan]::FromSeconds(20))
    }
    & sc.exe delete $serviceName | Out-Null
}
$installDir = Join-Path $env:ProgramFiles 'REVision SSH Agent'
$shortcut = Join-Path $env:ProgramData 'Microsoft\Windows\Start Menu\Programs\RE-Vision SSH Agent.lnk'
$webShortcut = Join-Path $env:ProgramData 'Microsoft\Windows\Start Menu\Programs\RE-Vision SSH Commands.url'
$legacyShortcut = Join-Path $env:ProgramData 'Microsoft\Windows\Start Menu\Programs\RE-Vision SSH Legacy Editor.lnk'
Remove-Item -LiteralPath $installDir -Recurse -Force -ErrorAction SilentlyContinue
Remove-Item -LiteralPath $shortcut -Force -ErrorAction SilentlyContinue
Remove-Item -LiteralPath $webShortcut -Force -ErrorAction SilentlyContinue
Remove-Item -LiteralPath $legacyShortcut -Force -ErrorAction SilentlyContinue
if ($PurgeData) {
    Remove-Item -LiteralPath (Join-Path $env:ProgramData 'WinSshAgent') -Recurse -Force -ErrorAction SilentlyContinue
}
Write-Host 'RE:Vision SSH Agent service and manager removed.'
if (-not $PurgeData) { Write-Host 'The canonical WinSshAgent command catalog and service token were preserved. The legacy REVisionSshAgent directory was not touched.' }

# Intentionally data-preserving maintenance uninstall.
# The installer is update-oriented; this script is included only for future use.
# It removes the Windows Agent service only if it points to this installation.
$ErrorActionPreference = 'Stop'
$serviceName = 'REVisionWindowsAgent'
$installedExe = Join-Path $env:ProgramFiles 'REVision Windows Agent\Revision.WindowsAgent.exe'
$svc = Get-CimInstance Win32_Service -Filter "Name='$serviceName'" -ErrorAction SilentlyContinue
if (-not $svc) { Write-Host 'Windows Agent service is already absent.'; exit 0 }
$path = [Environment]::ExpandEnvironmentVariables($svc.PathName).Trim().Trim('"')
if ($path -ine [IO.Path]::GetFullPath($installedExe)) {
    throw "Service path does not match this installation; refusing to remove it: $path"
}
Stop-Service -Name $serviceName -Force -ErrorAction SilentlyContinue
& sc.exe delete $serviceName | Out-Null
if ($LASTEXITCODE -ne 0) { throw "sc.exe delete failed: $LASTEXITCODE" }
Write-Host 'Windows Agent service removed. ProgramData and all SSH data were retained.'

param(
    [Parameter(Mandatory = $true)]
    [string]$InstallScriptPath,
    [Parameter(Mandatory = $true)]
    [string]$PayloadPath
)

$ErrorActionPreference = 'Stop'
$logDir = Join-Path $env:ProgramData 'RevisionWindowsAgent\updates'
$logPath = Join-Path $logDir 'Install-VNext-diagnostic.log'

try {
    New-Item -ItemType Directory -Path $logDir -Force | Out-Null
    "=== RE:Vision Windows Agent installer diagnostic ===" | Set-Content -LiteralPath $logPath -Encoding UTF8
    "Started: $(Get-Date -Format o)" | Add-Content -LiteralPath $logPath -Encoding UTF8
    "PowerShell: $($PSVersionTable.PSVersion)" | Add-Content -LiteralPath $logPath -Encoding UTF8
    "Identity: $([Security.Principal.WindowsIdentity]::GetCurrent().Name)" | Add-Content -LiteralPath $logPath -Encoding UTF8
    "Install script: $InstallScriptPath" | Add-Content -LiteralPath $logPath -Encoding UTF8
    "Payload: $PayloadPath" | Add-Content -LiteralPath $logPath -Encoding UTF8

    if (-not (Test-Path -LiteralPath $InstallScriptPath -PathType Leaf)) {
        throw "Install script not found: $InstallScriptPath"
    }
    if (-not (Test-Path -LiteralPath $PayloadPath -PathType Leaf)) {
        throw "Payload not found: $PayloadPath"
    }

    "=== INSTALL SCRIPT OUTPUT ===" | Add-Content -LiteralPath $logPath -Encoding UTF8
    & $InstallScriptPath -PayloadPath $PayloadPath *>&1 |
        ForEach-Object { $_.ToString() | Add-Content -LiteralPath $logPath -Encoding UTF8 }

    "=== INSTALL SCRIPT FINISHED ===" | Add-Content -LiteralPath $logPath -Encoding UTF8
    exit 0
}
catch {
    "=== WRAPPER CAUGHT FAILURE ===" | Add-Content -LiteralPath $logPath -Encoding UTF8 -ErrorAction SilentlyContinue
    ($_ | Format-List * -Force | Out-String) | Add-Content -LiteralPath $logPath -Encoding UTF8 -ErrorAction SilentlyContinue
    if ($_.ScriptStackTrace) {
        $_.ScriptStackTrace | Add-Content -LiteralPath $logPath -Encoding UTF8 -ErrorAction SilentlyContinue
    }
    Write-Error $_
    exit 1
}

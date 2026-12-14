param(
    [Parameter(Mandatory = $true, ParameterSetName = 'Phrase')]
    [ValidatePattern('^[A-Za-z0-9_+/=-]{4,512}$')]
    [string]$PhraseBase64,

    [Parameter(ParameterSetName = 'Phrase')]
    [ValidatePattern('^[A-Za-z0-9_+/=-]{0,512}(Mandatory = $true, ParameterSetName = 'SystemAction')]
    [ValidateSet('lock', 'shutdown', 'restart', 'cancel-shutdown')]
    [string]$SystemAction
)

$ErrorActionPreference = 'Stop'
$serviceBase = 'http://127.0.0.1:47831'
$tokenPath = Join-Path $env:ProgramData 'REVisionSshAgent\service.token'
if (-not (Test-Path -LiteralPath $tokenPath)) {
    throw 'RE:Vision SSH Agent service token is missing. Run the SSH Agent installer as Administrator.'
}
$token = (Get-Content -LiteralPath $tokenPath -Raw).Trim()
if ($token.Length -lt 32) { throw 'RE:Vision SSH Agent service token is invalid.' }
$headers = @{ Authorization = 'Bearer ' + $token }

if ($PSCmdlet.ParameterSetName -eq 'SystemAction') {
    $body = @{ action = $SystemAction } | ConvertTo-Json -Compress
    $result = Invoke-RestMethod -Uri ($serviceBase + '/v1/ssh-manager/system-action') -Method Post -Headers $headers -ContentType 'application/json; charset=utf-8' -Body $body -TimeoutSec 15
    if (-not $result.accepted) { throw ('RE:Vision SSH Agent did not execute system action: ' + $SystemAction) }
    Write-Output ('REVISION_SSH_SYSTEM_ACTION=' + $result.action)
    Write-Output ('REVISION_SSH_EXECUTED=' + $result.accepted)
    Write-Output ('REVISION_SSH_EXECUTOR=' + $result.executedBy)
    exit 0
}

$encoded = $PhraseBase64.Replace('-', '+').Replace('_', '/')
switch ($encoded.Length % 4) { 2 { $encoded += '==' } 3 { $encoded += '=' } }
$phrase = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($encoded)).Trim()
if ([string]::IsNullOrWhiteSpace($phrase)) { throw 'Empty voice phrase.' }

$deviceName = ''
if (-not [string]::IsNullOrWhiteSpace($DeviceNameBase64)) {
    $deviceEncoded = $DeviceNameBase64.Replace('-', '+').Replace('_', '/')
    switch ($deviceEncoded.Length % 4) { 2 { $deviceEncoded += '==' } 3 { $deviceEncoded += '=' } }
    $deviceName = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($deviceEncoded)).Trim()
}
$body = @{ phrase = $phrase; deviceName = $deviceName } | ConvertTo-Json -Compress
$result = Invoke-RestMethod -Uri ($serviceBase + '/v1/ssh-manager/execute') -Method Post -Headers $headers -ContentType 'application/json; charset=utf-8' -Body $body -TimeoutSec 20
if (-not $result.accepted -or -not $result.executed) { throw 'RE:Vision SSH Agent did not execute the command.' }
Write-Output ('REVISION_SSH_COMMAND=' + $result.command)
Write-Output ('REVISION_SSH_MATCHED_BY=' + $result.matchedBy)
Write-Output ('REVISION_SSH_EXECUTED=' + $result.executed)
Write-Output 'REVISION_SSH_EXECUTOR=REVisionSshAgent'
)]
    [string]$DeviceNameBase64,

    [Parameter(Mandatory = $true, ParameterSetName = 'SystemAction')]
    [ValidateSet('lock', 'shutdown', 'restart', 'cancel-shutdown')]
    [string]$SystemAction
)

$ErrorActionPreference = 'Stop'
$serviceBase = 'http://127.0.0.1:47831'
$tokenPath = Join-Path $env:ProgramData 'REVisionSshAgent\service.token'
if (-not (Test-Path -LiteralPath $tokenPath)) {
    throw 'RE:Vision SSH Agent service token is missing. Run the SSH Agent installer as Administrator.'
}
$token = (Get-Content -LiteralPath $tokenPath -Raw).Trim()
if ($token.Length -lt 32) { throw 'RE:Vision SSH Agent service token is invalid.' }
$headers = @{ Authorization = 'Bearer ' + $token }

if ($PSCmdlet.ParameterSetName -eq 'SystemAction') {
    $body = @{ action = $SystemAction } | ConvertTo-Json -Compress
    $result = Invoke-RestMethod -Uri ($serviceBase + '/v1/ssh-manager/system-action') -Method Post -Headers $headers -ContentType 'application/json; charset=utf-8' -Body $body -TimeoutSec 15
    if (-not $result.accepted) { throw ('RE:Vision SSH Agent did not execute system action: ' + $SystemAction) }
    Write-Output ('REVISION_SSH_SYSTEM_ACTION=' + $result.action)
    Write-Output ('REVISION_SSH_EXECUTED=' + $result.accepted)
    Write-Output ('REVISION_SSH_EXECUTOR=' + $result.executedBy)
    exit 0
}

$encoded = $PhraseBase64.Replace('-', '+').Replace('_', '/')
switch ($encoded.Length % 4) { 2 { $encoded += '==' } 3 { $encoded += '=' } }
$phrase = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($encoded)).Trim()
if ([string]::IsNullOrWhiteSpace($phrase)) { throw 'Empty voice phrase.' }

$body = @{ phrase = $phrase } | ConvertTo-Json -Compress
$result = Invoke-RestMethod -Uri ($serviceBase + '/v1/ssh-manager/execute') -Method Post -Headers $headers -ContentType 'application/json; charset=utf-8' -Body $body -TimeoutSec 20
if (-not $result.accepted -or -not $result.executed) { throw 'RE:Vision SSH Agent did not execute the command.' }
Write-Output ('REVISION_SSH_COMMAND=' + $result.command)
Write-Output ('REVISION_SSH_MATCHED_BY=' + $result.matchedBy)
Write-Output ('REVISION_SSH_EXECUTED=' + $result.executed)
Write-Output 'REVISION_SSH_EXECUTOR=REVisionSshAgent'

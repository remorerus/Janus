param(
    [Parameter(Mandatory = $true)]
    # Accept both standard Base64 (+ / =) and URL-safe Base64 (- _), including optional padding.
    [ValidatePattern('^[A-Za-z0-9+/_=-]{4,8192}$')]
    [string]$PhraseBase64
)
$ErrorActionPreference = 'Stop'
$encoded = $PhraseBase64.Replace('-', '+').Replace('_', '/')
switch ($encoded.Length % 4) {
    0 { }
    2 { $encoded += '==' }
    3 { $encoded += '=' }
    1 { throw 'Invalid Base64 length for voice phrase.' }
}
try {
    $phrase = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($encoded)).Trim()
}
catch {
    throw 'PhraseBase64 is not valid Base64.'
}
if ([string]::IsNullOrWhiteSpace($phrase)) { throw 'Empty voice phrase.' }

# Windows Agent owns the SSH catalog and launches UI actions in the active desktop session.
$body = @{ phrase = $phrase } | ConvertTo-Json -Compress
try {
    $result = Invoke-RestMethod -Uri 'http://127.0.0.1:47821/v1/ssh-manager/execute' -Method Post -ContentType 'application/json; charset=utf-8' -Body $body -TimeoutSec 15
    if (-not $result.accepted) { throw 'Windows Agent did not accept the SSH command.' }
    Write-Output ('REVISION_SSH_COMMAND=' + $result.command)
    Write-Output ('REVISION_SSH_EXECUTED=' + $result.executed)
}
catch {
    $detail = $_.ErrorDetails.Message
    if ([string]::IsNullOrWhiteSpace($detail)) { $detail = $_.Exception.Message }
    throw ('RE:Vision SSH Agent: ' + $detail)
}

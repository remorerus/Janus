param([Parameter(Mandatory = $true)][string]$ExePath)
$ErrorActionPreference = 'Stop'
if (-not (Test-Path -LiteralPath $ExePath)) { throw "SSH service executable not found: $ExePath" }

$listener = [System.Net.Sockets.TcpListener]::new([System.Net.IPAddress]::Loopback, 0)
$listener.Start()
$port = ([System.Net.IPEndPoint]$listener.LocalEndpoint).Port
$listener.Stop()

$root = Join-Path $env:RUNNER_TEMP ('revision-ssh-service-smoke-' + [guid]::NewGuid().ToString('N'))
$data = Join-Path $root 'data'
New-Item -ItemType Directory -Force -Path $data | Out-Null
$tokenBytes = New-Object byte[] 48
$rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
try { $rng.GetBytes($tokenBytes) } finally { $rng.Dispose() }
$token = [Convert]::ToBase64String($tokenBytes)
[System.IO.File]::WriteAllText((Join-Path $data 'service.token'), $token, [System.Text.Encoding]::ASCII)

$names = @('REVISION_AGENT_PORT','REVISION_AGENT_DISCOVERY_PORT','REVISION_AGENT_DATA_DIR','REVISION_SSH_DATA_DIR','REVISION_AGENT_SERVICE_NAME','REVISION_AGENT_LOOPBACK_ONLY')
$old = @{}
foreach ($name in $names) { $old[$name] = [Environment]::GetEnvironmentVariable($name, 'Process') }
$process = $null
$client = [System.Net.Http.HttpClient]::new()
try {
    $env:REVISION_AGENT_PORT = [string]$port
    $env:REVISION_AGENT_DISCOVERY_PORT = '0'
    $env:REVISION_AGENT_DATA_DIR = $data
    $env:REVISION_SSH_DATA_DIR = $data
    $env:REVISION_AGENT_SERVICE_NAME = 'REVisionSshAgentSmoke'
    $env:REVISION_AGENT_LOOPBACK_ONLY = 'true'

    $process = Start-Process -FilePath $ExePath -PassThru -WindowStyle Hidden
    $base = "http://127.0.0.1:$port"
    $ready = $false
    for ($i = 0; $i -lt 20; $i++) {
        if ($process.HasExited) { throw "SSH service exited during startup with code $($process.ExitCode)." }
        try {
            $response = $client.GetAsync($base + '/v1/ssh-manager/commands').GetAwaiter().GetResult()
            if ($response.IsSuccessStatusCode) { $ready = $true; break }
        } catch { }
        Start-Sleep -Milliseconds 500
    }
    if (-not $ready) { throw 'SSH service did not start its loopback API.' }

    $json = [System.Net.Http.StringContent]::new('{"phrase":"__smoke_no_match__","deviceName":"smoke"}', [System.Text.Encoding]::UTF8, 'application/json')
    $unauthorized = $client.PostAsync($base + '/v1/ssh-manager/execute', $json).GetAwaiter().GetResult()
    if ([int]$unauthorized.StatusCode -ne 401) { throw "SSH execute endpoint should reject missing token; received $([int]$unauthorized.StatusCode)." }

    $client.DefaultRequestHeaders.Authorization = [System.Net.Http.Headers.AuthenticationHeaderValue]::new('Bearer', $token)
    $json2 = [System.Net.Http.StringContent]::new('{"phrase":"__smoke_no_match__","deviceName":"smoke"}', [System.Text.Encoding]::UTF8, 'application/json')
    $authorized = $client.PostAsync($base + '/v1/ssh-manager/execute', $json2).GetAwaiter().GetResult()
    if ([int]$authorized.StatusCode -ne 404) { throw "Authenticated SSH execute endpoint should return 404 for an unknown phrase; received $([int]$authorized.StatusCode)." }

    $client.DefaultRequestHeaders.Authorization = $null
    $json3 = [System.Net.Http.StringContent]::new('{"action":"__unsupported__"}', [System.Text.Encoding]::UTF8, 'application/json')
    $systemAction = $client.PostAsync($base + '/v1/ssh-manager/system-action', $json3).GetAwaiter().GetResult()
    if ([int]$systemAction.StatusCode -ne 401) { throw "SSH system-action endpoint should reject missing token; received $([int]$systemAction.StatusCode)." }

    Write-Host 'SSH service smoke test passed: loopback startup, catalog endpoint, token enforcement, and system-action protection.'
}
finally {
    $client.Dispose()
    if ($process -and -not $process.HasExited) { Stop-Process -Id $process.Id -Force -ErrorAction SilentlyContinue }
    foreach ($name in $names) { [Environment]::SetEnvironmentVariable($name, $old[$name], 'Process') }
    Remove-Item -LiteralPath $root -Recurse -Force -ErrorAction SilentlyContinue
}

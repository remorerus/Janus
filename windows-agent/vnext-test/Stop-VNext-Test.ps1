# Stops only the isolated vNext test process. Does not delete any data.
$ErrorActionPreference = 'Stop'

$testData = Join-Path $env:ProgramData 'RevisionWindowsAgent-VNextTest'
$stateFile = Join-Path $testData 'test-process.json'
if (-not (Test-Path -LiteralPath $stateFile)) {
    Write-Host 'Файл состояния тестового запуска не найден. Никакие процессы не тронуты.' -ForegroundColor Yellow
    return
}

$state = Get-Content -LiteralPath $stateFile -Raw | ConvertFrom-Json
$pidToStop = [int]$state.pid
$expectedExe = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot 'Revision.WindowsAgent.exe'))
$process = Get-CimInstance Win32_Process -Filter "ProcessId = $pidToStop" -ErrorAction SilentlyContinue

if (-not $process) {
    Remove-Item -LiteralPath $stateFile -Force
    Write-Host 'Тестовый процесс уже завершён.' -ForegroundColor Yellow
    return
}

if ([string]::IsNullOrWhiteSpace($process.ExecutablePath) -or
    ([IO.Path]::GetFullPath($process.ExecutablePath) -ine $expectedExe)) {
    throw "PID $pidToStop не совпадает с путём тестового EXE. Процесс не остановлен."
}

Stop-Process -Id $pidToStop -Force
Wait-Process -Id $pidToStop -Timeout 10 -ErrorAction SilentlyContinue
Remove-Item -LiteralPath $stateFile -Force
Write-Host 'Тестовый экземпляр остановлен. Данные, каталог команд и резервные копии сохранены.' -ForegroundColor Green

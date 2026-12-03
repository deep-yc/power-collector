$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot

function Run($cmd) { cmd /c $cmd; return $LASTEXITCODE }

$dockerBin = 'C:\Program Files\Docker\Docker\resources\bin'
if (Test-Path -LiteralPath $dockerBin) { $env:PATH = "$dockerBin;$env:PATH" }

$null = Run 'docker compose version >nul 2>&1'
$composeV2 = ($LASTEXITCODE -eq 0)

Write-Host "==> Stopping containers..." -ForegroundColor Cyan
if ($composeV2) { $null = Run 'docker compose down' }
else { $null = Run 'docker-compose down' }

Write-Host "==> Done. Volumes are kept; use 'down -v' to wipe data." -ForegroundColor Green

exit 0

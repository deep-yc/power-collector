param(
    [switch]$NoBrowser
)

$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot

function Step($m) { Write-Host "==> $m" -ForegroundColor Cyan }
function Fail($m) { Write-Host "!!  $m" -ForegroundColor Red; exit 1 }

# Native commands write to stderr, which trips ErrorActionPreference=Stop.
# Always go through cmd /c so exit codes are reliable.
function Run($cmd) { cmd /c $cmd; return $LASTEXITCODE }

Step "power-collector one-click launcher"

# 1) Docker CLI on PATH (Docker Desktop often is not in PATH)
$dockerBin = 'C:\Program Files\Docker\Docker\resources\bin'
if (Test-Path -LiteralPath $dockerBin) { $env:PATH = "$dockerBin;$env:PATH" }

# 2) Start Docker Desktop if the engine is down
$null = Run 'docker info >nul 2>&1'
if ($LASTEXITCODE -ne 0) {
    Step "Docker is not running, starting Docker Desktop..."
    $candidates = @(
        'D:\commonlyused\Docker Desktop.exe',
        'C:\Program Files\Docker\Docker\Docker Desktop.exe',
        (Join-Path $env:LOCALAPPDATA 'Docker\Docker Desktop.exe')
    )
    $exe = $null
    foreach ($c in $candidates) {
        if ($c -and (Test-Path -LiteralPath $c)) { $exe = $c; break }
    }
    if (-not $exe) { Fail "Docker Desktop not found. Install Docker Desktop first." }
    Start-Process -FilePath $exe
    $ready = $false
    for ($i = 0; $i -lt 60; $i++) {
        Start-Sleep -Seconds 3
        $null = Run 'docker info >nul 2>&1'
        if ($LASTEXITCODE -eq 0) { $ready = $true; break }
    }
    if (-not $ready) { Fail "Docker engine not ready after 180s. Start Docker Desktop manually and retry." }
}

# 3) Build the jar on first run
$jar = Join-Path $PSScriptRoot 'target\power-collector-0.1.0.jar'
if (-not (Test-Path -LiteralPath $jar)) {
    Step "Building jar (first run, may take a few minutes)..."
    Push-Location $PSScriptRoot
    mvn -q -s .mvn\settings.xml -Dmaven.repo.local=.m2repo -DskipTests package
    $code = $LASTEXITCODE
    Pop-Location
    if ($code -ne 0) { Fail "Maven build failed." }
}

# 4) Pick compose command: v2 plugin or legacy binary
$null = Run 'docker compose version >nul 2>&1'
$composeV2 = ($LASTEXITCODE -eq 0)

# 5) Start containers
Step "Starting containers (tdengine / redis / app)..."
if ($composeV2) { $null = Run 'docker compose up -d --build' }
else { $null = Run 'docker-compose up -d --build' }
if ($LASTEXITCODE -ne 0) { Fail "docker compose up failed." }

# 6) Wait until the API answers
Step "Waiting for the app to become ready..."
$ok = $false
for ($i = 0; $i -lt 60; $i++) {
    try {
        $r = Invoke-WebRequest -Uri 'http://127.0.0.1:8080/api/status' -UseBasicParsing -TimeoutSec 3
        if ($r.StatusCode -eq 200) { $ok = $true; break }
    } catch { }
    Start-Sleep -Seconds 2
}
if (-not $ok) { Fail "App did not respond in 120s. Check logs with: docker logs power-app" }

# 7) Open the dashboard
if (-not $NoBrowser) { Start-Process 'http://127.0.0.1:8080/' }

Write-Host ""
Write-Host "==============================================" -ForegroundColor Green
Write-Host " power-collector is running" -ForegroundColor Green
Write-Host "==============================================" -ForegroundColor Green
Write-Host " Dashboard : http://127.0.0.1:8080/"
Write-Host " Status    : http://127.0.0.1:8080/api/status"
Write-Host " IEC104    : 127.0.0.1:2404  (slave)"
Write-Host " TDengine  : http://127.0.0.1:6041  (root/taosdata)"
Write-Host " Redis     : 127.0.0.1:6380"
Write-Host ""
Write-Host " Stop      : double-click stop.bat"
Write-Host ""

exit 0

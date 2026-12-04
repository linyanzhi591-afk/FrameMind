$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

function Require-Command([string]$Name, [string]$Hint) {
  if (-not (Get-Command $Name -ErrorAction SilentlyContinue)) { throw "Missing $Name. $Hint" }
}

function Test-DockerReady {
  # Windows PowerShell 5.1 treats native stderr as an error record.
  $ErrorActionPreference = 'SilentlyContinue'
  docker info *> $null
  return ($LASTEXITCODE -eq 0)
}

function Wait-Docker {
  if (Test-DockerReady) { return }
  $desktopPaths = @(
    "$env:LOCALAPPDATA\Programs\DockerDesktop\Docker Desktop.exe",
    "$env:ProgramFiles\Docker\Docker\Docker Desktop.exe",
    "$env:LOCALAPPDATA\Docker\Docker Desktop.exe"
  )
  $desktop = $desktopPaths | Where-Object { Test-Path -LiteralPath $_ } | Select-Object -First 1
  if (-not $desktop) {
    throw 'Docker engine is unavailable. Start Docker Desktop in Linux containers mode, then run again.'
  }
  if (-not (Get-Process -Name 'Docker Desktop' -ErrorAction SilentlyContinue)) {
    Write-Host 'Starting Docker Desktop...'
    Start-Process -FilePath $desktop -WindowStyle Hidden
  }
  Write-Host 'Waiting for Docker Linux engine (up to 180 seconds)...'
  $deadline = (Get-Date).AddSeconds(180)
  do {
    if (Test-DockerReady) { return }
    Start-Sleep -Seconds 3
  } while ((Get-Date) -lt $deadline)
  throw 'Docker did not become ready. Open Docker Desktop, finish any first-run setup, and check its WSL/Linux engine status. Then run again.'
}

function Wait-Backend([string]$HealthUrl) {
  Write-Host "Waiting for backend health check: $HealthUrl (up to 300 seconds)..."
  $deadline = (Get-Date).AddSeconds(300)
  do {
    try {
      $health = Invoke-RestMethod -Uri $HealthUrl -TimeoutSec 3 -ErrorAction Stop
      if ($health.code -eq 0 -and $health.data -eq 'UP') {
        Write-Host 'Backend is ready. Starting frontend...'
        return
      }
    } catch {
      # Connection failures are expected while Spring Boot is starting.
    }
    Start-Sleep -Seconds 2
  } while ((Get-Date) -lt $deadline)
  throw "Backend did not become healthy within 300 seconds. Check the backend window. Frontend was not started. URL: $HealthUrl"
}

try {
  Require-Command 'docker' 'Install and start Docker Desktop.'
  Require-Command 'java' 'Install JDK 21.'
  Require-Command 'node' 'Install Node.js 22.'
  if (-not (Test-Path '.env')) {
    Copy-Item '.env.example' '.env'
    throw 'Created .env. Set SILICONFLOW_API_KEY and replace example passwords, then run again.'
  }
  # Read configuration as data; never execute .env as a script.
  foreach ($line in [System.IO.File]::ReadAllLines((Join-Path $root '.env'))) {
    if ($line -match '^\s*([A-Za-z_][A-Za-z0-9_]*)\s*=(.*)$') {
      $name = $Matches[1]
      $value = $Matches[2].Trim()
      if ($value.Length -ge 2 -and (
        ($value.StartsWith("'") -and $value.EndsWith("'")) -or
        ($value.StartsWith('"') -and $value.EndsWith('"'))
      )) { $value = $value.Substring(1, $value.Length - 2) }
      [Environment]::SetEnvironmentVariable($name, $value, 'Process')
    }
  }
  Wait-Docker
  docker compose --env-file .env config --quiet
  if ($LASTEXITCODE -ne 0) { throw 'Docker Compose configuration is invalid. Check .env.' }
  Write-Host 'Starting database and middleware...'
  docker compose --env-file .env up -d --wait --wait-timeout 120
  if ($LASTEXITCODE -ne 0) { throw 'Failed to start middleware.' }
  if (-not (Test-Path 'client/node_modules')) {
    Push-Location client
    try {
      npm ci
      if ($LASTEXITCODE -ne 0) { throw 'Failed to install frontend dependencies.' }
    } finally { Pop-Location }
  }
  $backendPort = if ($env:SERVER_PORT) { $env:SERVER_PORT } else { '9090' }
  $backendHost = if ($env:SERVER_ADDRESS -and $env:SERVER_ADDRESS -ne '0.0.0.0') { $env:SERVER_ADDRESS } else { '127.0.0.1' }
  $healthUri = [UriBuilder]::new('http', $backendHost, [int]$backendPort, '/health')
  Write-Host 'Starting backend...'
  Start-Process powershell.exe -ArgumentList @('-NoExit','-Command',"Set-Location '$root\server'; .\mvnw.cmd spring-boot:run")
  Wait-Backend $healthUri.Uri.AbsoluteUri
  Start-Process powershell.exe -ArgumentList @('-NoExit','-Command',"Set-Location '$root\client'; npm run dev -- --host 127.0.0.1")
  Start-Sleep -Seconds 2
  Start-Process 'http://localhost:5173'
  Write-Host 'Started. Open http://localhost:5173'
} catch {
  Write-Host "[ERROR] $($_.Exception.Message)" -ForegroundColor Red
  exit 1
}

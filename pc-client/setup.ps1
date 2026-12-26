#Requires -Version 5.1
<#
.SYNOPSIS
    Sets up the SyncMesh Windows PC Client virtual environment, installs prebuilt wheels,
    and configures Windows Defender Firewall rules for SyncMesh ports.
#>
param(
    [switch]$SkipFirewall
)

$ErrorActionPreference = "Stop"
$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location $ScriptDir

Write-Host "=== SyncMesh PC Client Setup ===" -ForegroundColor Cyan

# 1. Locate Python 3
$PythonExe = $null
foreach ($cand in @("python", "py")) {
    $cmd = Get-Command $cand -ErrorAction SilentlyContinue
    if ($cmd) {
        $PythonExe = $cand
        break
    }
}
if (-not $PythonExe) {
    Write-Error "Python 3 not found in PATH. Please install Python 3.10+ (64-bit) first."
    exit 1
}

# 2. Create virtual environment if missing
$VenvDir = Join-Path $ScriptDir ".venv"
$VenvPython = Join-Path $VenvDir "Scripts\python.exe"
if (-not (Test-Path $VenvPython)) {
    Write-Host "[1/3] Creating virtual environment at $VenvDir..." -ForegroundColor Yellow
    if ($PythonExe -eq "py") {
        & py -3 -m venv $VenvDir
    } else {
        & python -m venv $VenvDir
    }
    if ($LASTEXITCODE -ne 0) { throw "Failed to create Python virtual environment." }
} else {
    Write-Host "[1/3] Virtual environment already exists at $VenvDir." -ForegroundColor Green
}

# 3. Install prebuilt binary wheels only (fast, no local compilation)
Write-Host "[2/3] Installing prebuilt wheels (numpy, scipy, sounddevice, soundfile)..." -ForegroundColor Yellow
& $VenvPython -m pip install --upgrade pip --quiet
& $VenvPython -m pip install --only-binary=:all: -r (Join-Path $ScriptDir "requirements.txt")
if ($LASTEXITCODE -ne 0) {
    Write-Warning "Strict --only-binary failed for a package; retrying with --prefer-binary..."
    & $VenvPython -m pip install --prefer-binary -r (Join-Path $ScriptDir "requirements.txt")
    if ($LASTEXITCODE -ne 0) { throw "Failed to install Python dependencies." }
}
Write-Host "[2/3] Dependencies installed successfully." -ForegroundColor Green

# 4. Configure Windows Defender Firewall rules (UDP 47470, TCP 47471, UDP 47472)
if ($SkipFirewall) {
    Write-Host "[3/3] Skipping firewall setup (-SkipFirewall)." -ForegroundColor DarkGray
} else {
    $IsAdmin = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole(
        [Security.Principal.WindowsBuiltInRole]::Administrator
    )
    if (-not $IsAdmin) {
        Write-Warning "[3/3] Not running as Administrator. Re-run this script as Admin to add Windows Defender Firewall rules for UDP 47470, TCP 47471, UDP 47472."
    } else {
        Write-Host "[3/3] Configuring Windows Defender Firewall rules (Inbound & Outbound)..." -ForegroundColor Yellow
        $Rules = @(
            @{ Name = "SyncMesh Discovery UDP 47470 (In)";  Dir = "Inbound";  Proto = "UDP"; Port = 47470 },
            @{ Name = "SyncMesh Discovery UDP 47470 (Out)"; Dir = "Outbound"; Proto = "UDP"; Port = 47470 },
            @{ Name = "SyncMesh Control TCP 47471 (In)";    Dir = "Inbound";  Proto = "TCP"; Port = 47471 },
            @{ Name = "SyncMesh Control TCP 47471 (Out)";   Dir = "Outbound"; Proto = "TCP"; Port = 47471 },
            @{ Name = "SyncMesh Audio UDP 47472 (In)";      Dir = "Inbound";  Proto = "UDP"; Port = 47472 },
            @{ Name = "SyncMesh Audio UDP 47472 (Out)";     Dir = "Outbound"; Proto = "UDP"; Port = 47472 }
        )
        foreach ($r in $Rules) {
            $existing = Get-NetFirewallRule -DisplayName $r.Name -ErrorAction SilentlyContinue
            if ($existing) {
                Remove-NetFirewallRule -DisplayName $r.Name | Out-Null
            }
            New-NetFirewallRule `
                -DisplayName $r.Name `
                -Direction $r.Dir `
                -Protocol $r.Proto `
                -LocalPort $r.Port `
                -Action Allow `
                -Profile Any `
                -Description "SyncMesh multi-speaker audio sync & DSP" | Out-Null
        }
        Write-Host "[3/3] Firewall rules configured for UDP 47470, TCP 47471, and UDP 47472." -ForegroundColor Green
    }
}

# 5. Create Desktop shortcut icon for one-click launch
$DesktopDir = [Environment]::GetFolderPath("Desktop")
$LauncherBat = Join-Path $ScriptDir "launch_syncmesh.bat"
$IconFile = Join-Path $ScriptDir "syncmesh.ico"
if ((Test-Path $DesktopDir) -and (Test-Path $LauncherBat)) {
    $ShortcutPath = Join-Path $DesktopDir "SyncMesh.lnk"
    $WshShell = New-Object -ComObject WScript.Shell
    $Shortcut = $WshShell.CreateShortcut($ShortcutPath)
    $Shortcut.TargetPath = $LauncherBat
    $Shortcut.WorkingDirectory = $ScriptDir
    if (Test-Path $IconFile) {
        $Shortcut.IconLocation = "$IconFile,0"
    }
    $Shortcut.Description = "Launch SyncMesh PC Client (http://localhost:8765)"
    $Shortcut.Save()
    Write-Host "[4/4] Desktop shortcut created at $ShortcutPath" -ForegroundColor Green
}

Write-Host ""
Write-Host "Setup complete! Double-click 'SyncMesh' on your Desktop or run:" -ForegroundColor Cyan
Write-Host "  .\.venv\Scripts\python.exe app.py" -ForegroundColor White

# ReelRelay launcher for Windows.
# Starts the local app in the background, then opens it in your default browser.
# This window shows the address and status; closing it leaves ReelRelay running.

[CmdletBinding()]
param(
    [int]$Port = 8080,
    [switch]$NoBrowser,
    [switch]$NoFollow,
    [switch]$Stop
)

$ErrorActionPreference = 'Stop'
# The launcher lives in scripts/; the project itself is one level up.
$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$Root = Split-Path -Parent $ScriptDir
Set-Location -LiteralPath $Root

$StateFile = Join-Path $Root '.reelrelay-state.json'
$LogFile = Join-Path $Root '.reelrelay-server.log'
$OutLogFile = Join-Path $Root '.reelrelay-server.out.log'

function Write-Step([string]$Message) {
    Write-Host "  $Message" -ForegroundColor Cyan
}

function Write-Warn([string]$Message) {
    Write-Host "  WARNING: $Message" -ForegroundColor Yellow
}

function Fail([string]$Message) {
    Write-Host ""
    Write-Host "  ERROR: $Message" -ForegroundColor Red
    Write-Host ""
    Read-Host "  Press Enter to close"
    exit 1
}

function Get-ReelRelayUrl([int]$Candidate) {
    try {
        $Health = Invoke-RestMethod -Uri "http://127.0.0.1:$Candidate/health" -TimeoutSec 1
        if ($Health.app -eq 'ReelRelay') {
            return "http://127.0.0.1:$Candidate/"
        }
    } catch {
        return $null
    }
    return $null
}

function Test-PortBusy([int]$Candidate) {
    $Client = New-Object System.Net.Sockets.TcpClient
    try {
        $Async = $Client.BeginConnect('127.0.0.1', $Candidate, $null, $null)
        if (-not $Async.AsyncWaitHandle.WaitOne(250)) { return $false }
        $Client.EndConnect($Async)
        return $true
    } catch {
        return $false
    } finally {
        $Client.Close()
    }
}

function Get-PortOwner([int]$Candidate) {
    try {
        $Connection = Get-NetTCPConnection -LocalPort $Candidate -State Listen -ErrorAction Stop |
            Select-Object -First 1
        if ($Connection) { return [int]$Connection.OwningProcess }
    } catch {
        # Older systems without Get-NetTCPConnection fall through.
    }
    return $null
}

function Read-LauncherState {
    if (-not (Test-Path -LiteralPath $StateFile)) { return $null }
    try {
        return (Get-Content -LiteralPath $StateFile -Raw | ConvertFrom-Json)
    } catch {
        return $null
    }
}

function Stop-BackgroundServer([int]$ProcessId) {
    # The server runs under a hidden cmd.exe, so /T also stops Python.
    & "$env:SystemRoot\System32\taskkill.exe" /PID $ProcessId /T /F *> $null
}

function Show-LiveLog {
    # Streams new lines as the server writes them. Closing this window or
    # pressing Ctrl+C only stops the viewer; the background app keeps running.
    if (-not (Test-Path -LiteralPath $LogFile)) {
        Write-Host '  No log file is available for this instance.' -ForegroundColor DarkGray
        return
    }

    Write-Host '  Recent server output:' -ForegroundColor DarkGray
    Get-Content -LiteralPath $LogFile -Tail 6 -ErrorAction SilentlyContinue |
        ForEach-Object { Write-Host "    $_" -ForegroundColor DarkGray }
    Write-Host ""
    Write-Host '  Streaming live requests below. Close this window anytime; ReelRelay keeps running.' -ForegroundColor DarkGray
    Write-Host ""
    Get-Content -LiteralPath $LogFile -Wait -Tail 0
}

# --------------------------------------------------------------------------- #
# Stop a background copy started by this launcher (`-Stop`)
# --------------------------------------------------------------------------- #

if ($Stop) {
    $State = Read-LauncherState
    $TargetProcess = 0
    if ($State -and $State.pid) { $TargetProcess = [int]$State.pid }
    if ($TargetProcess -le 0) {
        $Existing = Get-ReelRelayUrl 8080
        if ($Existing) { $TargetProcess = Get-PortOwner 8080 }
    }

    if ($TargetProcess -and $TargetProcess -gt 0) {
        Write-Step "Stopping ReelRelay (process $TargetProcess)..."
        Stop-BackgroundServer $TargetProcess
        Remove-Item -LiteralPath $StateFile -ErrorAction SilentlyContinue
        Start-Sleep -Milliseconds 600
        Write-Step 'ReelRelay has stopped.'
    } else {
        Write-Step 'ReelRelay is not running.'
    }

    # Keep the confirmation visible for a moment, then close without a prompt.
    Start-Sleep -Seconds 2
    exit 0
}

try {
    $Host.UI.RawUI.WindowTitle = 'ReelRelay - running in the background'
} catch {
    # Window title is cosmetic; ignore failures in unusual consoles.
}

Write-Host ""
Write-Host "  ReelRelay" -ForegroundColor Magenta
Write-Host "  Local video and audio downloader" -ForegroundColor DarkGray
Write-Host ""

# --------------------------------------------------------------------------- #
# 1. Find or create the Python environment
# --------------------------------------------------------------------------- #

$Python = Join-Path $Root '.venv\Scripts\python.exe'
$MinPython = '3.11'

function Test-PythonVersion([string]$Exe) {
    # Native commands write to stderr, and $ErrorActionPreference = 'Stop' turns
    # redirected stderr into a terminating error. Relax it for this probe.
    $Previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    & $Exe -c "import sys; raise SystemExit(0 if sys.version_info >= (3, 11) else 1)" *> $null
    $Result = $LASTEXITCODE -eq 0
    $ErrorActionPreference = $Previous
    return $Result
}

function Test-Dependencies([string]$Exe) {
    $Previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    & $Exe -c "import fastapi, uvicorn, yt_dlp" *> $null
    $Result = $LASTEXITCODE -eq 0
    $ErrorActionPreference = $Previous
    return $Result
}

function Test-FreeThreaded([string]$Exe) {
    # Free-threaded builds ("3.13t") have no prebuilt wheels for pydantic-core,
    # httptools, watchfiles or pyyaml, so pip would need a C/Rust toolchain.
    $Previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    $Value = (& $Exe -c "import sysconfig; print(int(sysconfig.get_config_var('Py_GIL_DISABLED') or 0))" 2>$null) |
        Select-Object -Last 1
    $ErrorActionPreference = $Previous
    return ("$Value".Trim() -eq '1')
}

function Remove-Venv {
    Remove-Item -LiteralPath (Join-Path $Root '.venv') -Recurse -Force -ErrorAction SilentlyContinue
}

# Creates .venv from the newest standard (GIL) Python that is 3.11 or newer.
# Returns $true when a usable environment exists.
function Initialize-Venv {
    $Previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'

    $Candidates = @()
    if (Get-Command py -ErrorAction SilentlyContinue) {
        $Listed = (& py -0p 2>$null) | Out-String
        $Versions = @()
        foreach ($Line in ($Listed -split "`r?`n")) {
            if ($Line -match '-V:(\d+\.\d+)(t?)') {
                if ($Matches[2] -ne 't') { $Versions += $Matches[1] }
            }
        }
        $Versions = $Versions | Sort-Object -Unique |
            ForEach-Object { [pscustomobject]@{ Tag = $_; Number = [version]$_ } } |
            Sort-Object Number -Descending |
            ForEach-Object { $_.Tag }
        foreach ($Tag in $Versions) { $Candidates += , @('py', "-$Tag") }
    }
    $Candidates += , @('python', $null)

    foreach ($Candidate in $Candidates) {
        $Exe = $Candidate[0]
        $VersionFlag = $Candidate[1]
        if (-not (Get-Command $Exe -ErrorAction SilentlyContinue)) { continue }

        if ($VersionFlag) {
            & py $VersionFlag -m venv .venv
        } else {
            & $Exe -m venv .venv
        }
        if (-not (Test-Path -LiteralPath $Python)) { Remove-Venv; continue }
        if (-not (Test-PythonVersion $Python)) { Remove-Venv; continue }
        if (Test-FreeThreaded $Python) { Remove-Venv; continue }

        $ErrorActionPreference = $Previous
        return $true
    }

    Remove-Venv
    $ErrorActionPreference = $Previous
    return $false
}

# An environment created earlier may use a Python that current yt-dlp releases
# no longer support, or a free-threaded build without wheels. Rebuild it.
if ((Test-Path -LiteralPath $Python) -and (-not (Test-PythonVersion $Python) -or (Test-FreeThreaded $Python))) {
    Write-Step 'Rebuilding the Python environment...'
    Remove-Venv
}

if (-not (Test-Path -LiteralPath $Python)) {
    Write-Step 'First run: creating the Python environment...'
    if (-not (Initialize-Venv)) {
        Fail "No usable Python was found. Install Python $MinPython or newer (the standard build, not the free-threaded one) from https://www.python.org/downloads/, tick ""Add Python to PATH"", then run this launcher again."
    }
}

# --------------------------------------------------------------------------- #
# 2. Make sure the dependencies are installed
# --------------------------------------------------------------------------- #

if (-not (Test-Dependencies $Python)) {
    Write-Step 'Installing the required packages (only the first time)...'
    $Previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    & $Python -m pip install --disable-pip-version-check --quiet --upgrade pip
    & $Python -m pip install --disable-pip-version-check --quiet -r requirements.txt
    $InstallExit = $LASTEXITCODE
    $ErrorActionPreference = $Previous
    if ($InstallExit -ne 0) {
        Fail 'Installing the required packages failed. Check your internet connection, then run this launcher again.'
    }
}

# --------------------------------------------------------------------------- #
# 3. Check ffmpeg (optional, but needed for 8K and audio conversion)
# --------------------------------------------------------------------------- #

$Previous = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
$Ffmpeg = (& $Python -c "import shutil; print(shutil.which('ffmpeg') or '')" 2>$null)
$ErrorActionPreference = $Previous
if (-not $Ffmpeg) {
    Write-Warn 'ffmpeg was not found. 8K merging and MP3/FLAC/M4A/WAV conversion will be disabled.'
    Write-Warn 'Install it with:  winget install Gyan.FFmpeg   then restart ReelRelay.'
    Write-Host ""
}

# --------------------------------------------------------------------------- #
# 4. Reuse a running copy, otherwise pick a free port
# --------------------------------------------------------------------------- #

$State = Read-LauncherState
$Existing = $null
if ($State -and $State.port) {
    $Existing = Get-ReelRelayUrl ([int]$State.port)
}
if (-not $Existing) {
    $Existing = Get-ReelRelayUrl 8080
}

if ($Existing) {
    Write-Step 'ReelRelay is already running. Opening it in your browser...'
    if (-not $NoBrowser) { Start-Process $Existing }
    Write-Host ""
    if (-not $NoFollow) { Show-LiveLog }
    exit 0
}

$StartPort = $Port
$Tries = 0
while ((Test-PortBusy $Port) -and $Tries -lt 20) {
    $Port++
    $Tries++
}
if (Test-PortBusy $Port) {
    Fail "No free port was found between $StartPort and $($StartPort + 20). Close other apps and try again."
}

$Url = "http://127.0.0.1:$Port/"

# --------------------------------------------------------------------------- #
# 5. Start the server in the background, then open the browser
# --------------------------------------------------------------------------- #

Write-Step "Starting ReelRelay at $Url"
Write-Step 'The server keeps running after this window is closed.'

Remove-Item -LiteralPath $LogFile -ErrorAction SilentlyContinue
Remove-Item -LiteralPath $OutLogFile -ErrorAction SilentlyContinue

# A tiny cmd wrapper gives the server its own hidden console and combines
# stdout and stderr in one log. Because it is detached, closing this launcher
# window does not stop the app; taskkill /T stops cmd.exe and Python together.
$Runner = Join-Path $env:TEMP 'reelrelay-background.cmd'
$RunnerLines = @(
    '@echo off',
    "`"$Python`" -m uvicorn main:app --host 127.0.0.1 --port $Port >> `"$LogFile`" 2>&1"
)
Set-Content -LiteralPath $Runner -Value $RunnerLines -Encoding ASCII

$Server = Start-Process -FilePath $Runner -WorkingDirectory $Root -WindowStyle Hidden -PassThru
@{ pid = $Server.Id; port = $Port } | ConvertTo-Json |
    Set-Content -LiteralPath $StateFile -Encoding ASCII

$Healthy = $false
for ($i = 0; $i -lt 120; $i++) {
    if ($Server.HasExited) { break }
    try {
        $Health = Invoke-RestMethod -Uri ($Url + 'health') -TimeoutSec 2
        if ($Health.app -eq 'ReelRelay') {
            $Healthy = $true
            break
        }
    } catch {
        # The app is still starting.
    }
    Start-Sleep -Milliseconds 500
}

if (-not $Healthy) {
    if ($Server.HasExited) {
        if (Test-Path -LiteralPath $LogFile) {
            Write-Host ""
            Get-Content -LiteralPath $LogFile -Tail 12 |
                ForEach-Object { Write-Host "  $_" -ForegroundColor DarkGray }
        }
        Remove-Item -LiteralPath $StateFile -ErrorAction SilentlyContinue
        Fail "ReelRelay could not start. See $LogFile."
    }
    Write-Warn "ReelRelay is taking longer than usual. Check $LogFile if the page does not load."
}

if (-not $NoBrowser) {
    Start-Process $Url
}

Write-Host ""
Write-Step "ReelRelay is running at $Url"
Write-Step 'It keeps running after you close this window.'
Write-Step 'To stop it, run:'
Write-Host "    `"$ScriptDir\run-reelrelay.bat`" -Stop" -ForegroundColor DarkGray
Write-Host ""

if (-not $NoFollow) { Show-LiveLog }

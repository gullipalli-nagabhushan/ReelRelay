# Creates the ReelRelay shortcut on your desktop.
# Run this once. After that, double-click the ReelRelay icon to start the app.

$ErrorActionPreference = 'Stop'
# This script lives in scripts/; the project itself is one level up.
$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$Root = Split-Path -Parent $ScriptDir
$Launcher = Join-Path $ScriptDir 'run-reelrelay.bat'
$Icon = Join-Path $Root 'static\img\reelrelay.ico'

Write-Host ""
Write-Host "  ReelRelay shortcut setup" -ForegroundColor Magenta
Write-Host ""

if (-not (Test-Path -LiteralPath $Launcher)) {
    Write-Host "  ERROR: run-reelrelay.bat was not found next to this script." -ForegroundColor Red
    Read-Host "  Press Enter to close"
    exit 1
}

function New-LauncherShortcut(
    [string]$Path,
    [string]$Arguments,
    [string]$Description
) {
    $Shell = New-Object -ComObject WScript.Shell
    $Shortcut = $Shell.CreateShortcut($Path)
    $Shortcut.TargetPath = $Launcher
    $Shortcut.Arguments = $Arguments
    $Shortcut.WorkingDirectory = $Root
    $Shortcut.Description = $Description
    $Shortcut.WindowStyle = 1  # normal window: shows progress and status
    if (Test-Path -LiteralPath $Icon) {
        $Shortcut.IconLocation = "$Icon,0"
    }
    $Shortcut.Save()
}

try {
    $Desktop = [Environment]::GetFolderPath('Desktop')
    if (-not $Desktop -or -not (Test-Path -LiteralPath $Desktop)) {
        throw 'The Desktop folder could not be located.'
    }

    $StartPath = Join-Path $Desktop 'ReelRelay.lnk'
    New-LauncherShortcut $StartPath '' 'Start ReelRelay and open it in your browser'

    # Older versions created a second "Stop ReelRelay" icon. Remove it so the
    # desktop only has the start shortcut; stopping is still available with
    # `scripts\run-reelrelay.bat -Stop`.
    $OldStopPath = Join-Path $Desktop 'Stop ReelRelay.lnk'
    if (Test-Path -LiteralPath $OldStopPath) {
        Remove-Item -LiteralPath $OldStopPath -Force -ErrorAction SilentlyContinue
    }

    Write-Host "  Done. ReelRelay is now on your desktop:" -ForegroundColor Green
    Write-Host "  $StartPath"
    Write-Host ""
    Write-Host "  Double-click ReelRelay whenever you want to download something."
    Write-Host "  It keeps running after the launcher window closes."
    Write-Host "  To stop it, run scripts\run-reelrelay.bat -Stop."
    Write-Host "  The first launch may take a minute while Python packages install."
} catch {
    Write-Host "  ERROR: The shortcut could not be created: $($_.Exception.Message)" -ForegroundColor Red
    Read-Host "  Press Enter to close"
    exit 1
}

Write-Host ""
Read-Host "  Press Enter to close"

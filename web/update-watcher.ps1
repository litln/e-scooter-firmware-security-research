<#
.SYNOPSIS
    Watches the e-scooter-firmware-security-research repo for a new build of the
    Ninebot BLE Toolkit web app, and when one shows up: stops the running exe,
    replaces the deployed folder with the new build, and relaunches it.

.DESCRIPTION
    There's no build server here -- "new version" means a new commit that touches
    web/releases/NinebotBLEToolkit-web-win.zip on the repo's main branch. This script
    polls GitHub's public commits API for that one file (no login needed, it's a
    public repo), and compares the latest commit SHA against the one it applied last
    time (recorded in .last-build-sha.txt inside the target folder).

    When the SHA changes:
      1. Stops any running NinebotBLEToolkit.exe process.
      2. Downloads the zip fresh from raw.githubusercontent.com.
      3. Wipes the target folder and extracts the new zip into it.
      4. Records the new SHA.
      5. Launches NinebotBLEToolkit.exe from the target folder.

    When the SHA hasn't changed but the exe isn't running, it just launches it --
    so starting this script always ends with the app up and running.

.PARAMETER TargetDir
    Where the app is deployed and run from. Defaults to the folder you asked for.

.PARAMETER CheckIntervalSeconds
    How often to poll for a new build while running in a loop. Default 300 (5 min).

.PARAMETER Once
    Check and update/launch a single time, then exit, instead of looping forever.
    Use this from Windows Task Scheduler instead of -Loop if you'd rather have
    Task Scheduler own the "every N minutes" part (see the schtasks command in the
    repo's chat/README notes) -- that survives logoff/reboot without a terminal
    window sitting open, which a never-ending loop here does not.

.EXAMPLE
    # One-off: update if needed, then launch, then exit. Good for Task Scheduler.
    powershell -ExecutionPolicy Bypass -File update-watcher.ps1 -Once

.EXAMPLE
    # Long-running: check every 5 minutes, forever, in this window.
    powershell -ExecutionPolicy Bypass -File update-watcher.ps1

.NOTES
    Written and syntax-reviewed on Linux (no Windows box available to actually run
    it on) -- it uses only built-in PowerShell cmdlets (Invoke-RestMethod,
    Invoke-WebRequest, Expand-Archive, Get-Process/Stop-Process, Start-Process),
    so it should run as-is on any Windows 10/11 PowerShell 5.1+, but it has not
    been run against real Windows. Try it and report back anything that breaks.
#>

param(
    [string]$TargetDir = "C:\Users\litnl\Desktop\Projects\NinebotBLEToolkit-web",
    [int]$CheckIntervalSeconds = 300,
    [switch]$Once
)

$ErrorActionPreference = 'Stop'

$RepoOwner = "litln"
$RepoName = "e-scooter-firmware-security-research"
$ZipRepoPath = "web/releases/NinebotBLEToolkit-web-win.zip"
$CommitsApiUrl = "https://api.github.com/repos/$RepoOwner/$RepoName/commits?path=$ZipRepoPath&per_page=1"
$RawZipUrl = "https://raw.githubusercontent.com/$RepoOwner/$RepoName/main/$ZipRepoPath"
$ExeName = "NinebotBLEToolkit"
$MarkerFile = Join-Path $TargetDir ".last-build-sha.txt"

function Get-LatestBuildSha {
    $headers = @{ "User-Agent" = "NinebotBLEToolkit-Updater" }
    # Wrapped in @(...) because PowerShell unwraps a single-element JSON array into a bare
    # object instead of a 1-item array, which would break the .Count/[0] checks below.
    $commits = @(Invoke-RestMethod -Uri $CommitsApiUrl -Headers $headers -UseBasicParsing)
    if (-not $commits -or $commits.Count -eq 0) {
        throw "GitHub returned no commits for $ZipRepoPath -- has it ever been pushed?"
    }
    return $commits[0].sha
}

function Get-AppliedBuildSha {
    if (Test-Path $MarkerFile) {
        return (Get-Content -Path $MarkerFile -Raw).Trim()
    }
    return ""
}

function Stop-RunningApp {
    Get-Process -Name $ExeName -ErrorAction SilentlyContinue | Stop-Process -Force -ErrorAction SilentlyContinue
}

function Install-NewBuild {
    param([string]$Sha)

    Write-Host "[update-watcher] New build detected ($Sha) -- updating $TargetDir ..."
    Stop-RunningApp
    Start-Sleep -Seconds 1

    $tmpZip = Join-Path $env:TEMP "NinebotBLEToolkit-web-win-$Sha.zip"
    Invoke-WebRequest -Uri $RawZipUrl -OutFile $tmpZip -UseBasicParsing

    if (Test-Path $TargetDir) {
        Remove-Item -Path $TargetDir -Recurse -Force
    }
    New-Item -ItemType Directory -Path $TargetDir -Force | Out-Null
    Expand-Archive -Path $tmpZip -DestinationPath $TargetDir -Force
    Remove-Item -Path $tmpZip -Force

    Set-Content -Path $MarkerFile -Value $Sha -NoNewline
    Write-Host "[update-watcher] Updated to $Sha."
}

function Start-App {
    $exePath = Join-Path $TargetDir "$ExeName.exe"
    if (-not (Test-Path $exePath)) {
        Write-Warning "[update-watcher] $exePath does not exist yet -- nothing to launch."
        return
    }
    Start-Process -FilePath $exePath
}

function Invoke-CheckCycle {
    try {
        $latestSha = Get-LatestBuildSha
        $appliedSha = Get-AppliedBuildSha
        $appRunning = Get-Process -Name $ExeName -ErrorAction SilentlyContinue

        if ($latestSha -ne $appliedSha) {
            Install-NewBuild -Sha $latestSha
            Start-App
        } elseif (-not $appRunning) {
            Write-Host "[update-watcher] Already up to date ($appliedSha); app not running -- launching."
            Start-App
        } else {
            Write-Host "[update-watcher] Already up to date ($appliedSha); app already running. Nothing to do."
        }
    } catch {
        Write-Warning "[update-watcher] Check failed: $_"
    }
}

if ($Once) {
    Invoke-CheckCycle
} else {
    Write-Host "[update-watcher] Watching for new builds every $CheckIntervalSeconds seconds. Ctrl+C to stop."
    while ($true) {
        Invoke-CheckCycle
        Start-Sleep -Seconds $CheckIntervalSeconds
    }
}

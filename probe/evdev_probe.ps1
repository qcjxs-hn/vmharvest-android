# Verify that raw evdev injection actually reaches Android on this device.
#
# Usage: powershell -ExecutionPolicy Bypass -File probe\evdev_probe.ps1 [-Serial 127.0.0.1:16384] [-X 360] [-Y 640]
#
# Steps:
#   1. resolve the touch device by ABS_MT_POSITION_X/Y capability (never by name)
#   2. dump the device's own event stream while injecting a tap in parallel
#   3. report whether the injected events came back out of /dev/input

param(
    [string]$Serial = '127.0.0.1:16384',
    [int]$X = 360,
    [int]$Y = 640
)

$ErrorActionPreference = 'Stop'
$adb = 'E:\android\sdk\platform-tools\adb.exe'

# Native stderr cannot be silenced with 2>$null in PowerShell 5; route through
# cmd so the noisy "could not get driver version for /dev/input/mouse1" line
# does not turn into a terminating NativeCommandError.
function Adb-Raw([string]$deviceArg, [string]$shellCmd) {
    $line = "`"$adb`" -s $deviceArg shell `"$shellCmd`" 2>nul"
    & cmd.exe /c $line
}

function Adb-Root([string]$cmd) {
    Adb-Raw $Serial "su -c '$cmd'"
}

# --- 1) resolve touch device -------------------------------------------------
$caps = Adb-Root 'getevent -pl'
$path = $null
$maxX = 0
$maxY = 0
foreach ($line in $caps) {
    if ($line -match '^add device \d+: (\S+)') { $cur = $Matches[1]; $hasX = $false; $hasY = $false }
    elseif ($line -match 'ABS_MT_POSITION_X\s*:.*max\s+(\d+)') { $hasX = $true; $curMaxX = [int]$Matches[1] }
    elseif ($line -match 'ABS_MT_POSITION_Y\s*:.*max\s+(\d+)') { $hasY = $true; $curMaxY = [int]$Matches[1] }
    if ($hasX -and $hasY -and -not $path) { $path = $cur; $maxX = $curMaxX; $maxY = $curMaxY }
}

if (-not $path) { Write-Output 'RESULT: no touch device'; exit 2 }
Write-Output "touch device : $path (max $maxX x $maxY)"

# --- 2) capture the device's own stream while injecting ----------------------
$seq = @(
    "sendevent $path 3 47 0",      # ABS_MT_SLOT 0
    "sendevent $path 3 57 7",      # ABS_MT_TRACKING_ID
    "sendevent $path 3 53 $X",     # ABS_MT_POSITION_X
    "sendevent $path 3 54 $Y",     # ABS_MT_POSITION_Y
    "sendevent $path 3 48 6",      # ABS_MT_TOUCH_MAJOR
    "sendevent $path 1 330 1",     # BTN_TOUCH down
    "sendevent $path 0 0 0",       # SYN_REPORT
    "sendevent $path 3 47 0",
    "sendevent $path 3 57 -1",     # tracking id -1 = lift
    "sendevent $path 1 330 0",
    "sendevent $path 0 0 0"
) -join '; '

$job = Start-Job -ScriptBlock {
    param($adb, $serial, $path)
    & cmd.exe /c "`"$adb`" -s $serial shell `"su -c 'timeout 3 getevent -lt $path'`" 2>nul"
} -ArgumentList $adb, $Serial, $path

Start-Sleep -Milliseconds 900
$inject = Adb-Root $seq
Write-Output "inject rc    : $(if ($inject) { $inject } else { 'ok (no stderr)' })"
Start-Sleep -Milliseconds 2600

$evts = Receive-Job $job -Wait -AutoRemoveJob
$hits = @($evts | Where-Object { $_ -match 'ABS_MT_POSITION_X|ABS_MT_TRACKING_ID|BTN_TOUCH' })

Write-Output '--- device stream (tap-related lines) ---'
$hits | Select-Object -First 20 | ForEach-Object { Write-Output $_ }

if ($hits.Count -gt 0) {
    Write-Output "RESULT: OK - $($hits.Count) injected events observed on $path"
    exit 0
} else {
    Write-Output 'RESULT: FAIL - events did not come back from the input device'
    exit 1
}

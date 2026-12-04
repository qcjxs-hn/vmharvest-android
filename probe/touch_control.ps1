# Control test: prove screenshots are stable, so a hash change is attributable
# to the injected touch rather than to animation / clock ticks on screen.
#
#   t0 -> shot
#   wait 2s, no touch -> shot        (must be identical: screen is static)
#   sendevent tap -> shot            (must differ)
#   return to the same screen, no touch -> shot (identical again)
#
# Screens must be static: use the Settings app scrolled to a stable list.

param([string]$Serial = '127.0.0.1:16384')

$ErrorActionPreference = 'Continue'
$adb = 'E:\android\sdk\platform-tools\adb.exe'
$out = Join-Path $PSScriptRoot 'shots'
New-Item -ItemType Directory -Force -Path $out | Out-Null

function AdbSh([string]$cmd) {
    & cmd.exe /c "`"$adb`" -s $Serial shell `"$cmd`" 2>nul"
}
function AdbRoot([string]$cmd) {
    AdbSh "su -c '$cmd'"
}
function Shot([string]$name) {
    $remote = '/data/local/tmp/probe-shot.png'
    AdbRoot "screencap -p $remote" | Out-Null
    $local = Join-Path $out "$name.png"
    & cmd.exe /c "`"$adb`" -s $Serial pull $remote `"$local`" 2>nul" | Out-Null
    if (-not (Test-Path $local)) { return 'MISSING' }
    return (Get-FileHash $local -Algorithm SHA256).Hash.Substring(0, 16)
}

$path = '/dev/input/event4'
$tid = 40

function SendeventTap([int]$x, [int]$y) {
    $script:tid++
    $seq = @(
        "sendevent $path 3 47 0", "sendevent $path 3 57 $($script:tid)",
        "sendevent $path 3 53 $x", "sendevent $path 3 54 $y",
        "sendevent $path 3 48 6", "sendevent $path 1 330 1", "sendevent $path 0 0 0",
        "sendevent $path 3 47 0", "sendevent $path 3 57 -1",
        "sendevent $path 1 330 0", "sendevent $path 0 0 0"
    ) -join '; '
    AdbRoot $seq | Out-Null
}

AdbRoot 'am force-stop com.android.settings' | Out-Null
AdbRoot 'am start -a android.settings.SETTINGS' | Out-Null
Start-Sleep -Seconds 5

$s1 = Shot 'ctl-1'
Start-Sleep -Seconds 3
$s2 = Shot 'ctl-2'
Write-Output "static frames      : $s1 / $s2  -> $(if ($s1 -eq $s2) { 'STABLE (good)' } else { 'FRAME ITSELF CHANGES' })"

SendeventTap 360 250
Start-Sleep -Seconds 3
$s3 = Shot 'ctl-after-tap'
Write-Output "after sendevent tap: $s3  -> $(if ($s3 -ne $s1) { 'CHANGED (delivery confirmed)' } else { 'no change' })"

# Back to the same screen, untouched: must match the original baseline.
AdbRoot 'am force-stop com.android.settings' | Out-Null
AdbRoot 'am start -a android.settings.SETTINGS' | Out-Null
Start-Sleep -Seconds 5
$s4 = Shot 'ctl-4'
Write-Output "restored frame     : $s4  -> $(if ($s4 -eq $s1) { 'SAME AS BASELINE (good)' } else { 'differs from baseline' })"

Write-Output ''
if ($s1 -eq $s2 -and $s4 -eq $s1 -and $s3 -ne $s1) {
    Write-Output 'RESULT: PROVEN - static screen is stable; a sendevent tap alone changes it'
    exit 0
} else {
    Write-Output 'RESULT: NOT PROVEN - see the three comparisons above'
    exit 1
}

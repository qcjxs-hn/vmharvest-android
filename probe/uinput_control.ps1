param([string]$Serial = "127.0.0.1:16384")
$ErrorActionPreference = "Continue"
$adb = "E:\android\sdk\platform-tools\adb.exe"
function AdbSh([string]$cmd) { & cmd.exe /c "`"$adb`" -s $Serial shell `"$cmd`" 2>nul" }
function AdbRoot([string]$cmd) { AdbSh "su -c '$cmd'" }
function Focus() {
    $line = AdbRoot "dumpsys window | grep -m1 mCurrentFocus"
    $text = ($line -join " ").Trim()
    if ($text -match "u0 ([^ /]+/[^ }]+)") { return $Matches[1] }
    return $text
}
function TapViaProbe([int]$x, [int]$y) {
    AdbSh "am broadcast -a com.vmharvest.agent.DEBUG_INPUT_PROBE -n com.vmharvest.agent/.DebugInputProbe --es mode uinput --ei x $x --ei y $y" | Out-Null
    Start-Sleep -Seconds 12
}
Write-Output "=== CONTROL: tap empty wallpaper at (360,700) ==="
AdbSh "input keyevent KEYCODE_HOME" | Out-Null
Start-Sleep -Seconds 3
$before = Focus
Write-Output ("  focus before : " + $before)
TapViaProbe 360 700
Start-Sleep -Seconds 3
$after = Focus
Write-Output ("  focus after  : " + $after)
if ($after -eq $before) {
    Write-Output "RESULT: CONTROL PASSED - inert tap left focus unchanged"
    exit 0
} else {
    Write-Output ("RESULT: CONTROL FAILED - focus moved to [" + $after + "]")
    exit 1
}

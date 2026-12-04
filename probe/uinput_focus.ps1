param([string]$Serial = "127.0.0.1:16384")

# Prove uinput delivery via WINDOW FOCUS instead of pixels.
# Launcher (720x1280) shows MT Manager near (622,455); tapping it must move
# focus to bin.mt.plus. Nothing else touches the screen, so a focus change is
# attributable to the injected tap.

$ErrorActionPreference = "Continue"
$adb = "E:\android\sdk\platform-tools\adb.exe"

function AdbSh([string]$cmd) {
    & cmd.exe /c "`"$adb`" -s $Serial shell `"$cmd`" 2>nul"
}
function AdbRoot([string]$cmd) { AdbSh "su -c '$cmd'" }

function Focus() {
    $line = AdbRoot "dumpsys window | grep -m1 mCurrentFocus"
    $text = ($line -join " ").Trim()
    if ($text -match "u0 ([^ /]+/[^ }]+)") { return $Matches[1] }
    return $text
}

function TapViaProbe([int]$x, [int]$y) {
    AdbRoot "logcat -c" | Out-Null
    AdbSh "am broadcast -a com.vmharvest.agent.DEBUG_INPUT_PROBE -n com.vmharvest.agent/.DebugInputProbe --es mode uinput --ei x $x --ei y $y" | Out-Null
    Start-Sleep -Seconds 12
    return ((AdbRoot "logcat -d -s vmharvest-probe:I") -join "`n")
}

Write-Output "=== CASE A: tap MT Manager at (622,455) ==="
AdbSh "input keyevent KEYCODE_HOME" | Out-Null
Start-Sleep -Seconds 3
$before = Focus
Write-Output ("  focus before : " + $before)
$log = TapViaProbe 622 455
if ($log -match "tap\(622,455\) = true") { Write-Output "  probe: tap OK" } else { Write-Output "  probe: tap NOT confirmed" }
Start-Sleep -Seconds 3
$after = Focus
Write-Output ("  focus after  : " + $after)

if ($after -ne $before -and $after -ne "") {
    Write-Output ("RESULT: focus changed from [" + $before + "] to [" + $after + "]")
    exit 0
} else {
    Write-Output ("RESULT: NO FOCUS CHANGE (" + $before + ")")
    exit 1
}

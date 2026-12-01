# Offline checker for android-failure-launch-spec.md section 5 (device-free items).
#
# Usage:
#   .\gradlew.bat --offline assembleDebug
#   powershell -ExecutionPolicy Bypass -File probe\run-spec-check.ps1
#
# Why not src/test + JUnit: Gradle runs with --offline here and junit is not in
# the cache, so adding testImplementation breaks the build. Instead we compile
# the minimal org.json / android.util.Log stand-ins from probe/javastub and run
# the plain-JVM checker against the compiled app classes.
$ErrorActionPreference = 'Stop'

$root = Split-Path -Parent $PSScriptRoot
$classes = Join-Path $root 'app\build\tmp\kotlin-classes\debug'
$stubOut = Join-Path $env:TEMP 'vmhv_stub'

if (-not (Test-Path $classes)) {
    throw "Run .\gradlew.bat --offline assembleDebug first; missing: $classes"
}

$stdlib = Get-ChildItem "$env:USERPROFILE\.gradle\caches\modules-2\files-2.1\org.jetbrains.kotlin\kotlin-stdlib" `
    -Recurse -Filter 'kotlin-stdlib-2.1.10.jar' -ErrorAction SilentlyContinue |
    Select-Object -First 1
if (-not $stdlib) { throw 'kotlin-stdlib-2.1.10.jar not found in the Gradle cache' }

Remove-Item $stubOut -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Path $stubOut -Force | Out-Null
$sources = Get-ChildItem (Join-Path $PSScriptRoot 'javastub') -Recurse -Filter *.java |
    ForEach-Object { $_.FullName }
& javac -encoding UTF-8 -d $stubOut $sources
if ($LASTEXITCODE -ne 0) { throw 'stub compilation failed' }

$cp = @($stubOut, $classes, $stdlib.FullName) -join ';'
$env:JAVA_TOOL_OPTIONS = '-Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8'
& java -cp $cp 'com.vmharvest.agent.engine.ScriptSpecCheck'
if ($LASTEXITCODE -ne 0) {
    throw "ScriptSpecCheck failed (exit $LASTEXITCODE)"
}

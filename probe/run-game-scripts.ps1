# Run after :app:compileDebugKotlin. Requires JDK 17+ and the project's Android SDK.
param([string]$Classes, [string]$AndroidSdk = $env:ANDROID_HOME)
$ErrorActionPreference = 'Stop'
$appRoot = Split-Path -Parent $PSScriptRoot
if (-not $Classes) { $Classes = Join-Path $appRoot 'app/build/tmp/kotlin-classes/debug' }
if (-not $AndroidSdk) { $AndroidSdk = $env:ANDROID_SDK_ROOT }
$androidJar = Join-Path $AndroidSdk 'platforms/android-35/android.jar'
$cache = Join-Path $env:USERPROFILE '.gradle/caches/modules-2/files-2.1/org.jetbrains.kotlin/kotlin-stdlib'
$stdlib = Get-ChildItem -LiteralPath $cache -Recurse -Filter 'kotlin-stdlib-2.1.10.jar' |
    Select-Object -First 1 -ExpandProperty FullName
if (-not $stdlib -or -not (Test-Path -LiteralPath $androidJar) -or
    -not (Test-Path -LiteralPath (Join-Path $Classes 'com/vmharvest/agent/GameScripts.class'))) {
    throw 'Missing compiled app classes, Kotlin runtime or Android SDK'
}
$temporaryRoot = [IO.Path]::GetFullPath([IO.Path]::GetTempPath()).TrimEnd('\', '/')
$scratch = Join-Path $temporaryRoot ('vmh-games-' + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $scratch | Out-Null
try {
    $cp = $scratch, $Classes, $stdlib, $androidJar -join [IO.Path]::PathSeparator
    $sources = Get-ChildItem -LiteralPath (Join-Path $PSScriptRoot 'javastub') -Recurse -Filter '*.java' |
        ForEach-Object FullName
    & javac -encoding UTF-8 -cp $cp -d $scratch @sources (Join-Path $PSScriptRoot 'GameScriptsCheck.java')
    if ($LASTEXITCODE -ne 0) { throw 'Compiling game script checks failed' }
    & java -XX:ActiveProcessorCount=2 -cp $cp GameScriptsCheck (Join-Path $scratch 'files')
    if ($LASTEXITCODE -ne 0) { throw 'Game script checks failed' }
} finally {
    if ([IO.Path]::GetDirectoryName([IO.Path]::GetFullPath($scratch)) -eq $temporaryRoot) {
        Remove-Item -LiteralPath $scratch -Recurse -Force
    }
}

$ErrorActionPreference = 'Stop'

$speakLoopRoot = Split-Path -Parent $PSScriptRoot
$jdkCandidates = Get-ChildItem -LiteralPath (Join-Path $speakLoopRoot '.toolchains\jdk17') -Directory -ErrorAction Stop
if ($jdkCandidates.Count -ne 1) {
    throw "Expected exactly one portable JDK under .toolchains/jdk17, found $($jdkCandidates.Count)."
}

$env:JAVA_HOME = $jdkCandidates[0].FullName
$env:ANDROID_SDK_ROOT = Join-Path $speakLoopRoot '.toolchains\android-sdk'
$env:ANDROID_HOME = $env:ANDROID_SDK_ROOT
$gradleHome = Join-Path $speakLoopRoot '.toolchains\gradle\gradle-9.5.0'
$env:Path = @(
    (Join-Path $env:JAVA_HOME 'bin')
    (Join-Path $gradleHome 'bin')
    (Join-Path $env:ANDROID_SDK_ROOT 'platform-tools')
    (Join-Path $env:ANDROID_SDK_ROOT 'cmdline-tools\latest\bin')
    $env:Path
) -join [IO.Path]::PathSeparator

Write-Host "JAVA_HOME=$env:JAVA_HOME"
Write-Host "ANDROID_SDK_ROOT=$env:ANDROID_SDK_ROOT"

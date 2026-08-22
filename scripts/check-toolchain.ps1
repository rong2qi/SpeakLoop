$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot 'dev-env.ps1')

& java -version
& gradle --version
& adb version

$requiredPaths = @(
    (Join-Path $env:ANDROID_SDK_ROOT 'platforms\android-37.0\android.jar')
    (Join-Path $env:ANDROID_SDK_ROOT 'build-tools\37.0.0\aapt2.exe')
)

foreach ($requiredPath in $requiredPaths) {
    if (-not (Test-Path -LiteralPath $requiredPath)) {
        throw "Missing required toolchain file: $requiredPath"
    }
}

Write-Host 'SpeakLoop toolchain check passed.'

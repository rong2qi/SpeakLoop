[CmdletBinding()]
param(
    [switch]$DryRun,
    [switch]$Help
)

if ($Help) {
    Write-Host 'Usage: .\scripts\build-personal-release.ps1 [-DryRun]'
    Write-Host 'Requires SPEAKLOOP_KEYSTORE_FILE, SPEAKLOOP_KEYSTORE_PASSWORD, SPEAKLOOP_KEY_ALIAS and SPEAKLOOP_KEY_PASSWORD.'
    Write-Host 'Optionally set SPEAKLOOP_PROD_BASE_URL to an HTTPS endpoint.'
    exit 0
}

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
if ($DryRun) {
    Write-Host 'DRY RUN: would require an existing absolute keystore path and all SPEAKLOOP_KEYSTORE_* variables, then build :androidApp:assembleProdRelease and verify its APK.'
    exit 0
}
$required = @('SPEAKLOOP_KEYSTORE_FILE', 'SPEAKLOOP_KEYSTORE_PASSWORD', 'SPEAKLOOP_KEY_ALIAS', 'SPEAKLOOP_KEY_PASSWORD')
$missing = @($required | Where-Object { [string]::IsNullOrWhiteSpace([Environment]::GetEnvironmentVariable($_)) })
if ($missing.Count -gt 0) {
    throw 'Personal signing key is not configured. Set all four SPEAKLOOP_KEYSTORE_* variables; this script never creates or replaces a key.'
}

$keystorePath = [Environment]::GetEnvironmentVariable('SPEAKLOOP_KEYSTORE_FILE')
if (-not [IO.Path]::IsPathFullyQualified($keystorePath)) { throw 'SPEAKLOOP_KEYSTORE_FILE must be an absolute path.' }
$keystoreItem = Get-Item -LiteralPath $keystorePath -Force
if ($keystoreItem.PSIsContainer) { throw 'SPEAKLOOP_KEYSTORE_FILE must point to a file.' }

$prodUrl = [Environment]::GetEnvironmentVariable('SPEAKLOOP_PROD_BASE_URL')
if (-not [string]::IsNullOrWhiteSpace($prodUrl) -and -not $prodUrl.StartsWith('https://', [StringComparison]::OrdinalIgnoreCase)) {
    throw 'SPEAKLOOP_PROD_BASE_URL must start with https://.'
}

. (Join-Path $PSScriptRoot 'dev-env.ps1')
$gradleArgs = @(':androidApp:assembleProdRelease', '--no-daemon')
if (-not [string]::IsNullOrWhiteSpace($prodUrl)) { $gradleArgs += "-Pspeakloop.prodBaseUrl=$prodUrl" }
$apkPath = Join-Path $root 'androidApp\build\outputs\apk\prod\release\androidApp-prod-release.apk'
$apksigner = Join-Path $env:ANDROID_SDK_ROOT 'build-tools\37.0.0\apksigner.bat'
if (-not (Test-Path -LiteralPath $apksigner)) { throw 'Android build-tools apksigner was not found.' }

Push-Location $root
try {
    & gradle @gradleArgs
    if ($LASTEXITCODE -ne 0) { throw 'Gradle personal release build failed.' }
    if (-not (Test-Path -LiteralPath $apkPath -PathType Leaf)) { throw 'Expected personal release APK was not produced.' }
    & $apksigner verify --verbose --print-certs $apkPath
    if ($LASTEXITCODE -ne 0) { throw 'APK signature verification failed.' }
    Write-Host ('APK SHA-256: ' + (Get-FileHash -LiteralPath $apkPath -Algorithm SHA256).Hash)
    Write-Host 'The apksigner certificate output above is the release certificate fingerprint evidence.'
} finally {
    Pop-Location
}

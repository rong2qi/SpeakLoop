[CmdletBinding()]
param(
    [switch]$VerifyOnly,
    [switch]$DryRun,
    [switch]$Help
)

if ($Help) {
    Write-Host 'Usage: .\scripts\verify-unsigned-release.ps1 [-VerifyOnly] [-DryRun]'
    Write-Host 'Builds and verifies the unsigned production APK precursor. It never creates, reads, or uses a signing key.'
    exit 0
}

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$apk = Join-Path $root 'androidApp\build\outputs\apk\prod\release\androidApp-prod-release-unsigned.apk'
$metadataDirectory = Join-Path $root 'artifacts\android'
$shaFile = Join-Path $metadataDirectory 'androidApp-prod-release-unsigned.apk.sha256'
$utf8NoBom = New-Object System.Text.UTF8Encoding($false)
$signingVariables = @('SPEAKLOOP_KEYSTORE_FILE', 'SPEAKLOOP_KEYSTORE_PASSWORD', 'SPEAKLOOP_KEY_ALIAS', 'SPEAKLOOP_KEY_PASSWORD')

if ($DryRun) {
    $action = if ($VerifyOnly) { 'verify' } else { 'build and verify' }
    Write-Host "DRY RUN: would $action the unsigned production APK without reading or creating a signing key."
    exit 0
}

function Require([bool]$Condition, [string]$Message) {
    if (-not $Condition) { throw $Message }
}

$configuredSigningVariables = @($signingVariables | Where-Object { -not [string]::IsNullOrWhiteSpace([Environment]::GetEnvironmentVariable($_)) })
Require ($configuredSigningVariables.Count -eq 0) 'Unsigned verification refuses to run while any SPEAKLOOP_KEYSTORE_* variable is configured.'

. (Join-Path $PSScriptRoot 'dev-env.ps1')
$buildTools = Join-Path $env:ANDROID_SDK_ROOT 'build-tools\37.0.0'
$apksigner = Join-Path $buildTools 'apksigner.bat'
$aapt2 = Join-Path $buildTools 'aapt2.exe'
$zipalign = Join-Path $buildTools 'zipalign.exe'
foreach ($tool in @($apksigner, $aapt2, $zipalign)) { Require (Test-Path -LiteralPath $tool -PathType Leaf) "Required Android build tool is missing: $tool" }

Push-Location $root
try {
    if (-not $VerifyOnly) {
        & gradle :androidApp:assembleProdRelease --no-daemon --console=plain
        if ($LASTEXITCODE -ne 0) { throw "Unsigned production APK build failed with exit code $LASTEXITCODE." }
    }
    Require (Test-Path -LiteralPath $apk -PathType Leaf) "Unsigned production APK is missing: $apk"
    Require ((Get-Item -LiteralPath $apk).Length -gt 0) 'Unsigned production APK is empty.'

    $savedErrorAction = $ErrorActionPreference
    try {
        $ErrorActionPreference = 'Continue'
        $signatureOutput = @(& $apksigner verify --verbose --print-certs $apk 2>&1)
        $signatureExitCode = $LASTEXITCODE
    } finally { $ErrorActionPreference = $savedErrorAction }
    Require ($signatureExitCode -ne 0) 'Unsigned precursor unexpectedly verifies as signed; use build-personal-release.ps1 for signed artifacts.'

    $badging = @(& $aapt2 dump badging $apk 2>&1)
    if ($LASTEXITCODE -ne 0) { throw 'aapt2 could not inspect the unsigned production APK.' }
    $badgingText = $badging -join "`n"
    Require ($badgingText -match "package: name='com\.fireprogram\.speakloop' versionCode='1' versionName='0\.1\.0'") 'APK package/version identity is incorrect.'
    Require ($badgingText -match "minSdkVersion:'35'") 'APK minSdkVersion must be 35.'
    Require ($badgingText -match "targetSdkVersion:'37'") 'APK targetSdkVersion must be 37.'

    $xmlTree = @(& $aapt2 dump xmltree $apk --file AndroidManifest.xml 2>&1)
    if ($LASTEXITCODE -ne 0) { throw 'aapt2 could not inspect AndroidManifest.xml.' }
    $manifestText = $xmlTree -join "`n"
    Require ($manifestText -match 'usesCleartextTraffic\(0x[0-9a-f]+\)=false') 'Production APK must disable cleartext traffic.'
    Require ($manifestText -match 'allowBackup\(0x[0-9a-f]+\)=false') 'Production APK must disable Android backup.'
    Require ($manifestText -notmatch 'debuggable\(0x[0-9a-f]+\)=true') 'Production APK must not be debuggable.'

    & $zipalign -c -P 16 4 $apk | Out-Null
    Require ($LASTEXITCODE -eq 0) 'Unsigned production APK is not correctly zip-aligned.'

    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $zip = [System.IO.Compression.ZipFile]::OpenRead($apk)
    try {
        $dexEntries = @($zip.Entries | Where-Object { $_.FullName -match '^classes\d*\.dex$' })
        Require ($dexEntries.Count -gt 0) 'Production APK contains no classes.dex payload.'
        $dexText = New-Object System.Text.StringBuilder
        foreach ($entry in $dexEntries) {
            $stream = $entry.Open()
            try {
                $memory = New-Object System.IO.MemoryStream
                try { $stream.CopyTo($memory); [void]$dexText.Append([System.Text.Encoding]::ASCII.GetString($memory.ToArray())) }
                finally { $memory.Dispose() }
            } finally { $stream.Dispose() }
        }
        $allDexText = $dexText.ToString()
        Require ($allDexText.Contains('https://speakloop.invalid')) 'Default production HTTPS endpoint marker is missing.'
        Require (-not $allDexText.Contains('http://127.0.0.1:8080')) 'Local cleartext endpoint leaked into the production APK.'
    } finally { $zip.Dispose() }

    New-Item -ItemType Directory -Force -Path $metadataDirectory | Out-Null
    $item = Get-Item -LiteralPath $apk
    $sha256 = (Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash
    [System.IO.File]::WriteAllLines($shaFile, @("$sha256  $($item.Name)"), $utf8NoBom)
    Write-Host "UNSIGNED_RELEASE_PASS path=$apk bytes=$($item.Length) sha256=$sha256 package=com.fireprogram.speakloop versionCode=1 versionName=0.1.0 minSdk=35 targetSdk=37 signed=false cleartext=false debuggable=false"
} finally {
    Pop-Location
}

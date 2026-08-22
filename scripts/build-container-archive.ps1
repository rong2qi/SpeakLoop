[CmdletBinding()]
param(
    [switch]$VerifyOnly,
    [switch]$DryRun,
    [switch]$Help
)

if ($Help) {
    Write-Host 'Usage: .\scripts\build-container-archive.ps1 [-VerifyOnly] [-DryRun]'
    Write-Host 'Builds and verifies a daemonless linux/amd64 Docker archive. It never loads, pushes, runs, or deploys the image.'
    exit 0
}

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$artifactDirectory = Join-Path $root 'artifacts\container'
$archive = Join-Path $artifactDirectory 'speakloop-server-0.1.0.tar'
$digestFile = Join-Path $artifactDirectory 'speakloop-server-0.1.0.digest'
$imageIdFile = Join-Path $artifactDirectory 'speakloop-server-0.1.0.id'
$shaFile = Join-Path $artifactDirectory 'speakloop-server-0.1.0.tar.sha256'
$expectedTag = 'speakloop-server:0.1.0'
$expectedMain = 'com.fireprogram.speakloop.server.MainKt'
$utf8NoBom = New-Object System.Text.UTF8Encoding($false)

if ($DryRun) {
    $action = if ($VerifyOnly) { 'verify' } else { 'build and verify' }
    Write-Host "DRY RUN: would $action $archive without loading, pushing, running, or deploying it."
    exit 0
}

function Require([bool]$Condition, [string]$Message) {
    if (-not $Condition) { throw $Message }
}
function Read-OneLine([string]$Path, [string]$Label) {
    Require (Test-Path -LiteralPath $Path -PathType Leaf) "$Label is missing: $Path"
    $lines = @(Get-Content -LiteralPath $Path)
    Require ($lines.Count -eq 1 -and -not [string]::IsNullOrWhiteSpace($lines[0])) "$Label must contain exactly one non-empty line."
    return $lines[0].Trim()
}
function Invoke-TarText([string[]]$Arguments, [string]$Label) {
    $text = @(& tar @Arguments 2>&1)
    if ($LASTEXITCODE -ne 0) { throw "$Label failed: $($text -join ' ')" }
    return ($text -join "`n")
}

Push-Location $root
try {
    if (-not $VerifyOnly) {
        . (Join-Path $PSScriptRoot 'dev-env.ps1')
        New-Item -ItemType Directory -Force -Path $artifactDirectory | Out-Null
        & gradle :server:jibBuildTar --no-configuration-cache --no-daemon --console=plain
        if ($LASTEXITCODE -ne 0) { throw "Jib archive build failed with exit code $LASTEXITCODE." }
    }

    Require ($null -ne (Get-Command tar -ErrorAction SilentlyContinue)) 'A tar command is required to verify the Docker archive.'
    Require (Test-Path -LiteralPath $archive -PathType Leaf) "Container archive is missing: $archive"
    Require ((Get-Item -LiteralPath $archive).Length -gt 0) 'Container archive is empty.'

    $digest = Read-OneLine $digestFile 'Image digest'
    $imageId = Read-OneLine $imageIdFile 'Image ID'
    Require ($digest -cmatch '^sha256:[0-9a-f]{64}$') 'Image digest is not a canonical sha256 digest.'
    Require ($imageId -cmatch '^sha256:[0-9a-f]{64}$') 'Image ID is not a canonical sha256 digest.'

    $manifestText = Invoke-TarText @('-xOf', $archive, 'manifest.json') 'Docker manifest read'
    try { $manifest = @($manifestText | ConvertFrom-Json) } catch { throw 'Docker manifest.json is not valid JSON.' }
    Require ($manifest.Count -eq 1) 'Docker archive must contain exactly one image manifest.'
    $repoTags = @($manifest[0].RepoTags)
    Require ($repoTags.Count -eq 1 -and $repoTags[0] -ceq $expectedTag) "Docker archive tag must be exactly $expectedTag."
    Require (-not [string]::IsNullOrWhiteSpace($manifest[0].Config)) 'Docker manifest is missing its config object.'
    Require (@($manifest[0].Layers).Count -gt 0) 'Docker manifest contains no layers.'

    $configText = Invoke-TarText @('-xOf', $archive, $manifest[0].Config) 'Docker config read'
    try { $config = $configText | ConvertFrom-Json } catch { throw 'Docker image config is not valid JSON.' }
    Require ($config.os -ceq 'linux') 'Container OS must be linux.'
    Require ($config.architecture -ceq 'amd64') 'Container architecture must be amd64.'
    Require ($config.config.User -ceq '10001:10001') 'Container must run as uid:gid 10001:10001.'
    Require ($config.config.WorkingDir -ceq '/opt/speakloop') 'Container working directory must be /opt/speakloop.'
    Require (@($config.config.Entrypoint).Count -gt 0 -and (@($config.config.Entrypoint) -contains $expectedMain)) 'Container entrypoint does not contain the exact server main class.'
    Require ($null -ne $config.config.ExposedPorts.'8080/tcp') 'Container must expose 8080/tcp.'

    $environment = @{}
    foreach ($entry in @($config.config.Env)) {
        Require ($entry -match '^[^=]+=') "Malformed image environment entry: $entry"
        $key, $value = $entry -split '=', 2
        Require (-not $environment.ContainsKey($key)) "Duplicate image environment key: $key"
        Require ($key -notmatch '(?i)(API_KEY|SECRET|PASSWORD|CREDENTIAL)') "Credential-like environment key must not be baked into the image: $key"
        $environment[$key] = $value
    }
    $expectedEnvironment = @{
        SERVER_HOST = '0.0.0.0'
        SERVER_PORT = '8080'
        APP_DATABASE_PATH = '/data/oral-practice.db'
        APP_PROVIDER = 'alibaba'
        APP_ASSESSMENT_PROVIDER = 'tencent_soe_n'
        APP_FAKE_PROVIDER_ENABLED = 'false'
        ALIBABA_PROVIDER_ENABLED = 'false'
        TENCENT_PROVIDER_ENABLED = 'false'
    }
    foreach ($key in $expectedEnvironment.Keys) {
        Require ($environment.ContainsKey($key) -and $environment[$key] -ceq $expectedEnvironment[$key]) "Image environment $key is missing or unsafe."
    }

    $temporaryRoot = Join-Path ([System.IO.Path]::GetTempPath()) ("speakloop-container-verify-" + [Guid]::NewGuid().ToString('N'))
    New-Item -ItemType Directory -Path $temporaryRoot | Out-Null
    try {
        & tar -xf $archive -C $temporaryRoot
        if ($LASTEXITCODE -ne 0) { throw 'Docker archive extraction failed.' }
        $dataDirectoryModes = New-Object 'System.Collections.Generic.List[string]'
        $keepFileModes = New-Object 'System.Collections.Generic.List[string]'
        foreach ($layer in @($manifest[0].Layers)) {
            $layerPath = Join-Path $temporaryRoot $layer
            Require (Test-Path -LiteralPath $layerPath -PathType Leaf) "Docker layer is missing: $layer"
            $listing = @(& tar -tvf $layerPath 2>&1)
            if ($LASTEXITCODE -ne 0) { throw "Docker layer listing failed: $layer" }
            foreach ($line in $listing) {
                if ($line -match '^(\S+).*\sdata/$') { $dataDirectoryModes.Add($Matches[1]) }
                if ($line -match '^(\S+).*\sdata/\.keep$') { $keepFileModes.Add($Matches[1]) }
            }
        }
        Require ($dataDirectoryModes.Count -eq 1 -and $dataDirectoryModes[0] -ceq 'drwxrwxrwx') 'Image /data directory must occur once with mode 0777 for the non-root volume mount.'
        Require ($keepFileModes.Count -eq 1 -and $keepFileModes[0] -ceq '-rw-r--r--') 'Image /data/.keep must occur once with mode 0644.'
    } finally {
        $tempBase = [System.IO.Path]::GetFullPath([System.IO.Path]::GetTempPath())
        $resolvedTemporary = [System.IO.Path]::GetFullPath($temporaryRoot)
        if ($resolvedTemporary.StartsWith($tempBase, [System.StringComparison]::OrdinalIgnoreCase) -and (Split-Path -Leaf $resolvedTemporary).StartsWith('speakloop-container-verify-', [System.StringComparison]::Ordinal)) {
            Remove-Item -LiteralPath $resolvedTemporary -Recurse -Force -ErrorAction SilentlyContinue
        }
    }

    $archiveItem = Get-Item -LiteralPath $archive
    $archiveSha256 = (Get-FileHash -LiteralPath $archive -Algorithm SHA256).Hash
    [System.IO.File]::WriteAllLines($shaFile, @("$archiveSha256  $($archiveItem.Name)"), $utf8NoBom)
    Write-Host "CONTAINER_ARCHIVE_PASS path=$archive bytes=$($archiveItem.Length) sha256=$archiveSha256 imageDigest=$digest imageId=$imageId os=linux architecture=amd64 user=10001:10001"
} finally {
    Pop-Location
}

[CmdletBinding()]
param(
    [switch]$DryRun,
    [switch]$Help
)

if ($Help) {
    Write-Host 'Usage: .\scripts\public-release-audit.ps1 [-DryRun]'
    Write-Host 'Audits the exact Git publishable file set for sensitive paths, links, oversized files, and high-confidence credential material. It does not commit or push.'
    exit 0
}

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
if ($DryRun) {
    Write-Host "DRY RUN: would audit the Git publishable file set under $root without committing or pushing."
    exit 0
}

function Fail([string]$Category, [string]$Path) {
    throw "Public release audit failed [$Category] in path: $Path"
}

Push-Location $root
try {
    $paths = @(& git ls-files --cached --others --exclude-standard)
    if ($LASTEXITCODE -ne 0) { throw 'Could not enumerate the Git publishable file set.' }
    if ($paths.Count -eq 0) { throw 'Git publishable file set is empty.' }
    if (@($paths | Where-Object { $_ -match '[\x00-\x1F\x7F]' }).Count -ne 0) { throw 'Public release audit refused a path containing a control character.' }
    if (@($paths | Group-Object | Where-Object { $_.Count -ne 1 }).Count -ne 0) { throw 'Public release audit refused duplicate paths.' }

    $forbiddenPath = '(?i)(^|/)(\.env$|artifacts|data|secrets|\.toolchains|\.gradle|build|out|reports)(/|$)'
    $forbiddenExtension = '(?i)\.(jks|keystore|p12|pfx|pem|key|db|db-wal|db-shm|log|pid|apk|aab|tar)$'
    $credentialPatterns = [ordered]@{
        PRIVATE_KEY = '-----BEGIN (?:RSA |EC |OPENSSH )?PRIVATE KEY-----'
        GITHUB_TOKEN = '(?<![A-Za-z0-9])gh[pousr]_[A-Za-z0-9]{32,}'
        AWS_ACCESS_KEY = '(?<![A-Z0-9])(?:AKIA|ASIA)[0-9A-Z]{16}(?![A-Z0-9])'
        TENCENT_SECRET_ID = '(?<![A-Za-z0-9])AKID[A-Za-z0-9]{13,}(?![A-Za-z0-9])'
        ALIBABA_ACCESS_KEY = '(?<![A-Za-z0-9])LTAI[A-Za-z0-9]{12,}(?![A-Za-z0-9])'
        OPENAI_STYLE_KEY = '(?<![A-Za-z0-9])sk-[A-Za-z0-9_-]{20,}(?![A-Za-z0-9_-])'
    }
    $textExtensions = @('.c', '.cpp', '.css', '.gradle', '.htm', '.html', '.java', '.js', '.json', '.kts', '.kt', '.md', '.properties', '.ps1', '.sh', '.toml', '.txt', '.xml', '.yaml', '.yml', '.example')
    $rootFull = [System.IO.Path]::GetFullPath($root).TrimEnd('\', '/') + [System.IO.Path]::DirectorySeparatorChar
    $totalBytes = 0L
    foreach ($relativePath in @($paths | Sort-Object)) {
        $normalized = $relativePath.Replace('\', '/')
        if ($normalized -match $forbiddenPath -or $normalized -match $forbiddenExtension) { Fail 'FORBIDDEN_PATH_OR_TYPE' $normalized }
        $full = [System.IO.Path]::GetFullPath((Join-Path $root $relativePath))
        if (-not $full.StartsWith($rootFull, [System.StringComparison]::OrdinalIgnoreCase)) { Fail 'PATH_ESCAPE' $normalized }
        if (-not (Test-Path -LiteralPath $full -PathType Leaf)) { Fail 'NOT_A_REGULAR_FILE' $normalized }
        $item = Get-Item -LiteralPath $full -Force
        if (($item.Attributes -band [System.IO.FileAttributes]::ReparsePoint) -ne 0) { Fail 'LINK_OR_REPARSE_POINT' $normalized }
        if ($item.Length -gt 5MB) { Fail 'OVERSIZED_SOURCE_FILE' $normalized }
        $totalBytes += $item.Length

        $extension = [System.IO.Path]::GetExtension($item.Name).ToLowerInvariant()
        $scanText = $textExtensions -contains $extension -or $item.Name -in @('.gitignore', 'Dockerfile')
        if ($scanText) {
            try { $content = [System.IO.File]::ReadAllText($full, (New-Object System.Text.UTF8Encoding($false, $true))) }
            catch { Fail 'NON_UTF8_TEXT_SOURCE' $normalized }
            foreach ($entry in $credentialPatterns.GetEnumerator()) {
                if ([regex]::IsMatch($content, $entry.Value, [System.Text.RegularExpressions.RegexOptions]::CultureInvariant)) { Fail $entry.Key $normalized }
            }
        } else {
            $bytes = [System.IO.File]::ReadAllBytes($full)
            $ascii = [System.Text.Encoding]::ASCII.GetString($bytes)
            if ($ascii -match '-----BEGIN (?:RSA |EC |OPENSSH )?PRIVATE KEY-----') { Fail 'PRIVATE_KEY_BINARY' $normalized }
        }
    }

    $requiredIgnoreRules = @('*.jks', '*.keystore', '.env', '.toolchains/', 'artifacts/', '*.db', '*.apk', '*.tar')
    $ignoreFile = Join-Path $root '.gitignore'
    if (-not (Test-Path -LiteralPath $ignoreFile -PathType Leaf)) { throw 'Public release audit requires .gitignore.' }
    $ignoreLines = @(Get-Content -LiteralPath $ignoreFile)
    foreach ($rule in $requiredIgnoreRules) {
        if ($ignoreLines -cnotcontains $rule) { throw "Public release audit requires exact .gitignore rule: $rule" }
    }

    Write-Host "PUBLIC_RELEASE_AUDIT_PASS files=$($paths.Count) bytes=$totalBytes remoteConfigured=$(@(& git remote).Count -gt 0) commitCreated=$false pushed=$false"
} finally {
    Pop-Location
}

[CmdletBinding()]
param(
    [switch]$RunVerification,
    [switch]$RunDependencyReports,
    [switch]$DryRun,
    [switch]$Help
)

if ($Help) {
    Write-Host 'Usage: .\scripts\precloud-evidence.ps1 [-RunVerification] [-RunDependencyReports] [-DryRun]'
    Write-Host 'Writes a local, redacted and hash-sealed release-evidence bundle under artifacts\precloud-evidence. It does not create an SBOM.'
    exit 0
}

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$stamp = [DateTime]::UtcNow.ToString('yyyyMMddTHHmmssZ')
$output = Join-Path $root ("artifacts\precloud-evidence\$stamp")
if ($DryRun) { Write-Host "DRY RUN: would write evidence to $output"; exit 0 }
New-Item -ItemType Directory -Force -Path $output | Out-Null
. (Join-Path $PSScriptRoot 'dev-env.ps1')

$utf8NoBom = New-Object System.Text.UTF8Encoding($false)
function Write-Utf8NoBom([string]$Path, [string[]]$Lines) {
    [System.IO.File]::WriteAllLines($Path, [string[]]$Lines, $utf8NoBom)
}
function Write-RedactedFile([string]$Path, [string[]]$Lines) {
    Write-Utf8NoBom $Path @($Lines | ForEach-Object { $_ -replace '(?i)(api[_-]?key|secret|password|token)\s*[:=]\s*\S+', '$1=<redacted>' })
}
function Get-RelativeBundlePath([string]$Path) {
    return $Path.Substring($output.Length).TrimStart('\', '/').Replace('\', '/')
}
function Add-Hash([System.Collections.Generic.List[string]]$Lines, [string]$Label, [string]$Path) {
    if (Test-Path -LiteralPath $Path -PathType Leaf) { $Lines.Add("$Label SHA-256: $((Get-FileHash -LiteralPath $Path -Algorithm SHA256).Hash)") }
    else { $Lines.Add("${Label}: NOT FOUND ($Path)") }
}
function Get-SourceInventory {
    $paths = @(& git ls-files --cached --others --exclude-standard)
    if ($LASTEXITCODE -ne 0) { throw 'Could not enumerate Git-tracked and untracked publishable source files.' }
    if (@($paths | Where-Object { $_ -match '[\x00-\x1F\x7F]' }).Count -ne 0) { throw 'Source inventory refused a path containing a control character.' }
    if (@($paths | Group-Object | Where-Object { $_.Count -ne 1 }).Count -ne 0) { throw 'Source inventory refused duplicate paths.' }
    $records = New-Object 'System.Collections.Generic.List[string]'
    foreach ($relative in @($paths | Sort-Object)) {
        if ([string]::IsNullOrWhiteSpace($relative)) { throw 'Source inventory refused an empty path.' }
        $full = Join-Path $root $relative
        if (-not (Test-Path -LiteralPath $full -PathType Leaf)) { throw "Source inventory refused non-file entry: $relative" }
        $file = Get-Item -LiteralPath $full -Force
        $records.Add("$($relative.Replace('\', '/'))`t$($file.Length)`t$((Get-FileHash -LiteralPath $full -Algorithm SHA256).Hash)")
    }
    $savedErrorAction = $ErrorActionPreference
    try {
        $ErrorActionPreference = 'Continue'
        $head = @(& git rev-parse --verify HEAD 2>$null)
        $headExitCode = $LASTEXITCODE
    } finally { $ErrorActionPreference = $savedErrorAction }
    if ($headExitCode -ne 0 -or $head.Count -ne 1) { $headValue = 'NONE'; $treeValue = 'NONE' }
    else {
        $headValue = $head[0].Trim()
        try {
            $ErrorActionPreference = 'Continue'
            # Quote the revision expression: PowerShell otherwise treats braces as
            # syntax instead of passing the complete rev to Git after a commit exists.
            $tree = @(& git rev-parse 'HEAD^{tree}' 2>$null)
            $treeExitCode = $LASTEXITCODE
        } finally { $ErrorActionPreference = $savedErrorAction }
        if ($treeExitCode -ne 0 -or $tree.Count -ne 1) { throw 'Could not resolve the Git tree for HEAD.' }
        $treeValue = $tree[0].Trim()
    }
    return [pscustomobject]@{ Records = @($records); Head = $headValue; Tree = $treeValue }
}
function Write-SourceInventory([object]$Inventory) {
    $path = Join-Path $output 'source-inventory.txt'
    Write-Utf8NoBom $path @($Inventory.Records)
    return $path
}
function Add-TestXmlEvidence(
    [System.Collections.Generic.List[string]]$Lines,
    [string[]]$ReportRoots,
    [Nullable[DateTime]]$NotBeforeUtc,
    [bool]$RequireCurrent
) {
    $tests = 0; $failures = 0; $errors = 0; $skipped = 0; $fileCount = 0
    $labels = @('shared', 'server', 'android')
    for ($rootIndex = 0; $rootIndex -lt $ReportRoots.Count; $rootIndex++) {
        $reportRoot = $ReportRoots[$rootIndex]
        if (-not (Test-Path -LiteralPath $reportRoot -PathType Container)) {
            $Lines.Add("Test report root missing: $reportRoot")
            if ($RequireCurrent) { throw "Current verification did not produce report root: $reportRoot" }
            continue
        }
        $files = @(Get-ChildItem -LiteralPath $reportRoot -File -Filter 'TEST-*.xml' | Sort-Object FullName)
        if ($RequireCurrent) {
            $files = @($files | Where-Object { $_.LastWriteTimeUtc -ge $NotBeforeUtc.Value })
            if ($files.Count -eq 0) { throw "Current verification produced no TEST-*.xml at or after $($NotBeforeUtc.Value.ToString('o')) in $reportRoot" }
        }
        $destinationDirectory = Join-Path $output ("test-results\" + $labels[$rootIndex])
        New-Item -ItemType Directory -Force -Path $destinationDirectory | Out-Null
        foreach ($file in $files) {
            $destination = Join-Path $destinationDirectory $file.Name
            if (Test-Path -LiteralPath $destination) { throw "Test XML bundle filename collision: $($labels[$rootIndex])/$($file.Name)" }
            try {
                [xml]$xml = Get-Content -LiteralPath $file.FullName
                foreach ($suite in @($xml.testsuite)) {
                    $tests += [int]$suite.tests; $failures += [int]$suite.failures; $errors += [int]$suite.errors; $skipped += [int]$suite.skipped
                }
                Copy-Item -LiteralPath $file.FullName -Destination $destination -ErrorAction Stop
            } catch { throw "Unreadable test XML: $($file.FullName)" }
            $fileCount++
            $Lines.Add("Test XML: $(Get-RelativeBundlePath $destination) SHA-256: $((Get-FileHash -LiteralPath $destination -Algorithm SHA256).Hash)")
        }
    }
    if ($RequireCurrent -and $fileCount -eq 0) { throw 'Current verification produced no eligible test XML.' }
    return "tests=$tests failures=$failures errors=$errors skipped=$skipped files=$fileCount"
}
function Require-StaticText([string]$Path, [string]$Pattern, [string]$Label) {
    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) { throw "Static gate source missing: $Label ($Path)" }
    if (-not (Select-String -LiteralPath $Path -Pattern $Pattern -Quiet)) { throw "Static gate failed: $Label" }
}
function Add-BundleInputHashes([System.Collections.Generic.List[string]]$Lines) {
    Get-ChildItem -LiteralPath $output -Recurse -File | Sort-Object FullName | ForEach-Object {
        if ($_.Name -notin @('manifest.txt', 'bundle-files.sha256')) {
            $Lines.Add("Bundle input: $(Get-RelativeBundlePath $_.FullName) SHA-256: $((Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash)")
        }
    }
}
function Write-BundleSeal {
    $seal = Join-Path $output 'bundle-files.sha256'
    $lines = New-Object 'System.Collections.Generic.List[string]'
    Get-ChildItem -LiteralPath $output -Recurse -File | Where-Object { $_.FullName -ne $seal } | Sort-Object FullName | ForEach-Object {
        $relative = Get-RelativeBundlePath $_.FullName
        if ($relative -match '[\x00-\x1F\x7F]') { throw 'Bundle seal refused a path containing a control character.' }
        $lines.Add("$((Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash)  $relative")
    }
    Write-Utf8NoBom $seal @($lines)
    return $seal
}
function Add-ContainerEvidence([System.Collections.Generic.List[string]]$Lines, [bool]$Current) {
    $containerDirectory = Join-Path $root 'artifacts\container'
    $archive = Join-Path $containerDirectory 'speakloop-server-0.1.0.tar'
    $digest = Join-Path $containerDirectory 'speakloop-server-0.1.0.digest'
    $imageId = Join-Path $containerDirectory 'speakloop-server-0.1.0.id'
    $tarSha = Join-Path $containerDirectory 'speakloop-server-0.1.0.tar.sha256'
    $required = @($archive, $digest, $imageId, $tarSha)
    if (@($required | Where-Object { -not (Test-Path -LiteralPath $_ -PathType Leaf) }).Count -ne 0) {
        if ($Current) { throw 'Current verification did not produce the complete container archive evidence set.' }
        $Lines.Add('Container archive: NOT FOUND (snapshot only; verification not run)')
        return
    }
    $digestValue = (Get-Content -LiteralPath $digest -Raw).Trim()
    $imageIdValue = (Get-Content -LiteralPath $imageId -Raw).Trim()
    if ($digestValue -cnotmatch '^sha256:[0-9a-f]{64}$' -or $imageIdValue -cnotmatch '^sha256:[0-9a-f]{64}$') { throw 'Container digest or image ID is malformed.' }
    $archiveItem = Get-Item -LiteralPath $archive
    $archiveHash = (Get-FileHash -LiteralPath $archive -Algorithm SHA256).Hash
    $shaFields = @((Get-Content -LiteralPath $tarSha -Raw).Trim() -split '\s+', 2)
    if ($shaFields.Count -ne 2 -or $shaFields[0] -cne $archiveHash -or $shaFields[1] -cne $archiveItem.Name) { throw 'Container archive SHA-256 sidecar does not match the archive.' }
    $bundleContainer = Join-Path $output 'container'
    New-Item -ItemType Directory -Force -Path $bundleContainer | Out-Null
    foreach ($path in @($digest, $imageId, $tarSha)) { Copy-Item -LiteralPath $path -Destination (Join-Path $bundleContainer (Split-Path -Leaf $path)) -ErrorAction Stop }
    $status = if ($Current) { 'CURRENT VERIFIED BUILD' } else { 'SNAPSHOT ONLY' }
    $Lines.Add("Container archive ($status): path=$archive bytes=$($archiveItem.Length) SHA-256=$archiveHash imageDigest=$digestValue imageId=$imageIdValue platform=linux/amd64 user=10001:10001; not loaded, run, pushed, or deployed.")
}
function Add-UnsignedApkEvidence([System.Collections.Generic.List[string]]$Lines, [bool]$Current) {
    $apk = Join-Path $root 'androidApp\build\outputs\apk\prod\release\androidApp-prod-release-unsigned.apk'
    $shaSidecar = Join-Path $root 'artifacts\android\androidApp-prod-release-unsigned.apk.sha256'
    if (-not (Test-Path -LiteralPath $apk -PathType Leaf) -or -not (Test-Path -LiteralPath $shaSidecar -PathType Leaf)) {
        if ($Current) { throw 'Current verification did not produce the unsigned production APK evidence.' }
        $Lines.Add('Unsigned production APK: NOT FOUND (snapshot only; verification not run)')
        return
    }
    $item = Get-Item -LiteralPath $apk
    $actualHash = (Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash
    $fields = @((Get-Content -LiteralPath $shaSidecar -Raw).Trim() -split '\s+', 2)
    if ($fields.Count -ne 2 -or $fields[0] -cne $actualHash -or $fields[1] -cne $item.Name) { throw 'Unsigned production APK SHA-256 sidecar does not match the APK.' }
    $bundleAndroid = Join-Path $output 'android'
    New-Item -ItemType Directory -Force -Path $bundleAndroid | Out-Null
    Copy-Item -LiteralPath $shaSidecar -Destination (Join-Path $bundleAndroid (Split-Path -Leaf $shaSidecar)) -ErrorAction Stop
    $status = if ($Current) { 'CURRENT VERIFIED BUILD' } else { 'SNAPSHOT ONLY' }
    $Lines.Add("Unsigned production APK ($status): path=$apk bytes=$($item.Length) SHA-256=$actualHash signed=false; precursor only, not distributable or device-tested.")
}

$manifest = New-Object 'System.Collections.Generic.List[string]'
$manifest.Add("SpeakLoop pre-cloud evidence: $stamp")
$manifest.Add("Workspace: $root")
$manifest.Add('This manifest contains no environment variable values or secrets.')
Push-Location $root
try {
    # Source-level assertions only: they neither instantiate a provider nor claim a reconciliation ran.
    Require-StaticText (Join-Path $root '.env.example') '^APP_PROVIDER=alibaba$' 'dialogue provider pin is Alibaba'
    Require-StaticText (Join-Path $root '.env.example') '^APP_ASSESSMENT_PROVIDER=tencent_soe_n$' 'assessment provider pin is Tencent SOE-N'
    Require-StaticText (Join-Path $root '.env.example') '^ALIBABA_PROVIDER_ENABLED=false$' 'sample Alibaba provider remains disabled'
    Require-StaticText (Join-Path $root '.env.example') '^TENCENT_PROVIDER_ENABLED=false$' 'sample Tencent provider remains disabled'
    Require-StaticText (Join-Path $root '.env.example') '^ALIBABA_ACTIVATION_APPROVED=false$' 'sample Alibaba activation remains unapproved'
    Require-StaticText (Join-Path $root '.env.example') '^TENCENT_ACTIVATION_APPROVED=false$' 'sample Tencent activation remains unapproved'
    Require-StaticText (Join-Path $root '.env.example') '^ALIBABA_SPIKE_DIALOGUE_SAMPLES=0$' 'sample Alibaba spike evidence remains absent'
    Require-StaticText (Join-Path $root '.env.example') '^TENCENT_SPIKE_ASSESSMENT_SAMPLES=0$' 'sample Tencent spike evidence remains absent'
    Require-StaticText (Join-Path $root 'gradle\libs.versions.toml') '^jib = "3\.5\.4"$' 'Jib plugin version is pinned'
    Require-StaticText (Join-Path $root 'server\build.gradle.kts') 'eclipse-temurin@sha256:90b7615cb81e3a75f69124fb480e48981c7d56dbc9f32c614d789d3a1c3e32fe' 'container base manifest is digest-pinned'
    Require-StaticText (Join-Path $root 'server\build.gradle.kts') 'user = "10001:10001"' 'container archive uses a non-root numeric user'
    Require-StaticText (Join-Path $root 'scripts\build-container-archive.ps1') ':server:jibBuildTar --no-configuration-cache' 'container build disables incompatible Gradle configuration caching'
    Require-StaticText (Join-Path $root 'scripts\verify-unsigned-release.ps1') 'UNSIGNED_RELEASE_PASS' 'unsigned production APK has a structural verification contract'
    Require-StaticText (Join-Path $root 'scripts\public-release-audit.ps1') 'PUBLIC_RELEASE_AUDIT_PASS' 'public source publication has a pre-push audit contract'
    Require-StaticText (Join-Path $root 'server\src\main\kotlin\com\fireprogram\speakloop\server\provider\OfficialProviderFoundation.kt') 'if \(!c\.enabled\) return ProviderGate\(ProviderAvailability\.DISABLED' 'official gate rejects a disabled provider'
    Require-StaticText (Join-Path $root 'server\src\main\kotlin\com\fireprogram\speakloop\server\provider\OfficialProviders.kt') 'requireGate\(providerId, config\)' 'official adapters check the gate before dialing'
    Require-StaticText (Join-Path $root 'server\src\main\kotlin\com\fireprogram\speakloop\server\Main.kt') 'args\.firstOrNull\(\) == "liability"' 'Main dispatches liability CLI before server startup'
    Require-StaticText (Join-Path $root 'server\src\main\kotlin\com\fireprogram\speakloop\server\cli\LiabilityCli.kt') 'setOf\("inspect", "reconcile"\)' 'offline liability inspect and reconcile commands exist'
    $routeFiles = @(Get-ChildItem -LiteralPath (Join-Path $root 'server\src\main\kotlin\com\fireprogram\speakloop\server\routes') -File -Filter '*.kt')
    if (@($routeFiles | Select-String -Pattern '\breconcile\s*\(').Count -ne 0) { throw 'Static gate failed: provider reconciliation must not be exposed from an HTTP route.' }
    $runbook = Join-Path $root 'docs\PRE_CLOUD_RUNBOOK.md'
    Require-StaticText $runbook 'same service account' 'offline liability runbook requires the same service account'
    Require-StaticText $runbook 'stdin' 'offline liability runbook requires stdin request handling'
    Require-StaticText $runbook 'Exit codes are:' 'offline liability runbook records CLI exit codes'
    if (Select-String -LiteralPath $runbook -Pattern 'no HTTP endpoint or CLI' -Quiet) { throw 'Static gate failed: runbook still claims there is no liability CLI.' }
    $manifest.Add('Static gates: dual provider pins; official adapters code-installed but sample activation/approval/spike gates deliberately incomplete (zero outbound); early offline liability CLI dispatch; no HTTP reconciliation route; runbook requires same-account stdin and exit-code handling. No reconciliation execution is claimed.')

    $initialInventory = Get-SourceInventory
    $inventoryPath = Write-SourceInventory $initialInventory
    $manifest.Add("Source inventory HEAD: $($initialInventory.Head); tree: $($initialInventory.Tree); entries: $($initialInventory.Records.Count); SHA-256: $((Get-FileHash -LiteralPath $inventoryPath -Algorithm SHA256).Hash)")

    $gitStatus = & git status --short --untracked-files=all 2>&1
    Write-RedactedFile (Join-Path $output 'git-status.txt') @($gitStatus | ForEach-Object { $_.ToString() })
    $untracked = @($gitStatus | Where-Object { $_.ToString() -match '^\?\?' })
    $manifest.Add("Git untracked entries: $($untracked.Count) (review before release)")
    $manifest.Add('Git status is captured in git-status.txt; untracked files are included in source-inventory.txt but excluded from ordinary Git diffs.')

    & $env:ComSpec /d /c 'java -version 2>&1' | Set-Content -LiteralPath (Join-Path $output 'java-version.txt') -Encoding UTF8
    & $env:ComSpec /d /c 'gradle --version 2>&1' | Set-Content -LiteralPath (Join-Path $output 'gradle-version.txt') -Encoding UTF8
    $adb = Get-Command adb -ErrorAction SilentlyContinue
    if ($null -ne $adb) { & $env:ComSpec /d /c 'adb version 2>&1' | Set-Content -LiteralPath (Join-Path $output 'adb-version.txt') -Encoding UTF8; $manifest.Add('adb: AVAILABLE') } else { $manifest.Add('adb: NOT AVAILABLE') }
    $docker = Get-Command docker -ErrorAction SilentlyContinue
    if ($null -ne $docker) { & $env:ComSpec /d /c 'docker version 2>&1' | Set-Content -LiteralPath (Join-Path $output 'docker-version.txt') -Encoding UTF8; $manifest.Add('docker: AVAILABLE') } else { $manifest.Add('docker: NOT AVAILABLE') }

    $verificationCommand = '. scripts/dev-env.ps1; gradle :shared:contract:test :server:test :androidApp:testLocalQaUnitTest :androidApp:assembleLocalQa :androidApp:compileLocalDebugAndroidTestKotlin :androidApp:compileProdReleaseKotlin --rerun-tasks --no-daemon'
    $manifest.Add("Verification command: $verificationCommand")
    $testReportRoots = @((Join-Path $root 'shared\contract\build\test-results\test'), (Join-Path $root 'server\build\test-results\test'), (Join-Path $root 'androidApp\build\test-results\testLocalDebugUnitTest'))
    if ($RunVerification) {
        $verificationStartUtc = [DateTime]::UtcNow
        $manifest.Add("Verification started UTC: $($verificationStartUtc.ToString('o'))")
        $savedErrorAction = $ErrorActionPreference
        try { $ErrorActionPreference = 'Continue'; & powershell -NoProfile -ExecutionPolicy Bypass -Command $verificationCommand 2>&1 | Tee-Object -FilePath (Join-Path $output 'verification.log'); $verificationExitCode = $LASTEXITCODE }
        finally { $ErrorActionPreference = $savedErrorAction }
        if ($verificationExitCode -ne 0) { throw "Verification command failed with exit code $verificationExitCode." }
        $currentTotals = Add-TestXmlEvidence $manifest $testReportRoots $verificationStartUtc $true
        $manifest.Add("Test XML current verification totals: $currentTotals")
        $smokeCommand = 'powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\local-e2e.ps1'
        $manifest.Add("Local process smoke command: $smokeCommand")
        $savedErrorAction = $ErrorActionPreference
        try { $ErrorActionPreference = 'Continue'; $smokeOutput = @(& powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $PSScriptRoot 'local-e2e.ps1') 2>&1 | Tee-Object -FilePath (Join-Path $output 'local-e2e.log')); $smokeExitCode = $LASTEXITCODE }
        finally { $ErrorActionPreference = $savedErrorAction }
        if ($smokeExitCode -ne 0) { throw "Local process smoke failed with exit code $smokeExitCode." }
        $smokePassLine = @($smokeOutput | ForEach-Object { $_.ToString() } | Where-Object { $_ -match '^\{.*\}$' } | Select-Object -Last 1)
        if ($smokePassLine.Count -ne 1) { throw 'Local process smoke did not emit one final JSON result.' }
        try { $smokeResult = $smokePassLine[0] | ConvertFrom-Json } catch { throw 'Local process smoke emitted invalid final JSON.' }
        if ($smokeResult.status -ne 'PASS' -or $smokeResult.websocket -ne 'conversation-scripted-ack' -or [int]$smokeResult.committedFen -ne 2 -or $smokeResult.storageSentinel -ne 'absent') { throw 'Local process smoke result did not satisfy the release evidence contract.' }
        $manifest.Add('Local process smoke: PASS websocket=conversation-scripted-ack committedFen=2 storageSentinel=absent')
        $containerCommand = 'powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\build-container-archive.ps1'
        $manifest.Add("Container archive command: $containerCommand")
        $savedErrorAction = $ErrorActionPreference
        try { $ErrorActionPreference = 'Continue'; $containerOutput = @(& powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $PSScriptRoot 'build-container-archive.ps1') 2>&1 | Tee-Object -FilePath (Join-Path $output 'container-build.log')); $containerExitCode = $LASTEXITCODE }
        finally { $ErrorActionPreference = $savedErrorAction }
        if ($containerExitCode -ne 0) { throw "Container archive build/verification failed with exit code $containerExitCode." }
        if (@($containerOutput | ForEach-Object { $_.ToString() } | Where-Object { $_ -match '^CONTAINER_ARCHIVE_PASS ' }).Count -ne 1) { throw 'Container archive verifier did not emit exactly one PASS contract.' }
        Add-ContainerEvidence $manifest $true
        $unsignedCommand = 'powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\verify-unsigned-release.ps1'
        $manifest.Add("Unsigned production APK command: $unsignedCommand")
        $savedErrorAction = $ErrorActionPreference
        try { $ErrorActionPreference = 'Continue'; $unsignedOutput = @(& powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $PSScriptRoot 'verify-unsigned-release.ps1') 2>&1 | Tee-Object -FilePath (Join-Path $output 'unsigned-release.log')); $unsignedExitCode = $LASTEXITCODE }
        finally { $ErrorActionPreference = $savedErrorAction }
        if ($unsignedExitCode -ne 0) { throw "Unsigned production APK build/verification failed with exit code $unsignedExitCode." }
        if (@($unsignedOutput | ForEach-Object { $_.ToString() } | Where-Object { $_ -match '^UNSIGNED_RELEASE_PASS ' }).Count -ne 1) { throw 'Unsigned production APK verifier did not emit exactly one PASS contract.' }
        Add-UnsignedApkEvidence $manifest $true
        $publicAuditCommand = 'powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\public-release-audit.ps1'
        $manifest.Add("Public source audit command: $publicAuditCommand")
        $savedErrorAction = $ErrorActionPreference
        try { $ErrorActionPreference = 'Continue'; $publicAuditOutput = @(& powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $PSScriptRoot 'public-release-audit.ps1') 2>&1 | Tee-Object -FilePath (Join-Path $output 'public-release-audit.log')); $publicAuditExitCode = $LASTEXITCODE }
        finally { $ErrorActionPreference = $savedErrorAction }
        if ($publicAuditExitCode -ne 0) { throw "Public source audit failed with exit code $publicAuditExitCode." }
        if (@($publicAuditOutput | ForEach-Object { $_.ToString() } | Where-Object { $_ -match '^PUBLIC_RELEASE_AUDIT_PASS ' }).Count -ne 1) { throw 'Public source audit did not emit exactly one PASS contract.' }
        $manifest.Add('Public source audit: PASS; no commit, remote-visibility change, push, or deployment performed.')
    } else {
        $snapshotTotals = Add-TestXmlEvidence $manifest $testReportRoots $null $false
        $manifest.Add("Test XML snapshot only (verification not run; historic or concurrent files are not current evidence): $snapshotTotals")
        Add-ContainerEvidence $manifest $false
        Add-UnsignedApkEvidence $manifest $false
    }
    if ($RunDependencyReports) {
        & $env:ComSpec /d /c 'gradle :server:dependencies --configuration runtimeClasspath --no-daemon 2>&1' | Set-Content -LiteralPath (Join-Path $output 'server-runtime-dependencies.txt') -Encoding UTF8
        if ($LASTEXITCODE -ne 0) { throw 'Server dependency report failed.' }
        & $env:ComSpec /d /c 'gradle :androidApp:dependencies --configuration prodReleaseRuntimeClasspath --no-daemon 2>&1' | Set-Content -LiteralPath (Join-Path $output 'android-runtime-dependencies.txt') -Encoding UTF8
        if ($LASTEXITCODE -ne 0) { throw 'Android dependency report failed.' }
        $manifest.Add('Dependency reports: generated; third-party license and notice review remains manual.')
    } else { $manifest.Add('Dependency reports: NOT GENERATED (run with -RunDependencyReports); no SBOM is claimed.') }

    Add-Hash $manifest 'APK signed prodRelease' (Join-Path $root 'androidApp\build\outputs\apk\prod\release\androidApp-prod-release.apk')
    $distDirectory = Join-Path $root 'server\build\install\server'
    if (Test-Path -LiteralPath $distDirectory) {
        Get-ChildItem -LiteralPath $distDirectory -Recurse -File | Sort-Object FullName | ForEach-Object {
            $relative = $_.FullName.Substring($distDirectory.Length).TrimStart('\').Replace('\', '/')
            $manifest.Add("server-dist/$relative SHA-256: $((Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash)")
        }
    } else { $manifest.Add('server-dist: NOT FOUND') }

    $finalInventory = Get-SourceInventory
    if (($initialInventory.Head -ne $finalInventory.Head) -or ($initialInventory.Tree -ne $finalInventory.Tree) -or (($initialInventory.Records -join "`n") -cne ($finalInventory.Records -join "`n"))) { throw 'Source inventory changed during evidence collection; refusing to claim a coherent bundle.' }
    $manifest.Add('Source inventory recheck: unchanged after verification, smoke, dependency reports, and distribution hashing.')
    Add-BundleInputHashes $manifest
} finally { Pop-Location }
Write-Utf8NoBom (Join-Path $output 'manifest.txt') @($manifest)
$sealPath = Write-BundleSeal
Write-Host "Evidence written to $output (integrity seal: $(Split-Path -Leaf $sealPath))"

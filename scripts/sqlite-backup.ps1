[CmdletBinding()]
param(
    [string]$DatabasePath,
    [string]$DestinationDirectory,
    [string]$Sqlite3Path = 'sqlite3',
    [switch]$ServiceStoppedAcknowledgement,
    [switch]$DryRun,
    [switch]$Help
)

if ($Help) {
    Write-Host 'Usage: .\scripts\sqlite-backup.ps1 -DatabasePath <db> -DestinationDirectory <dir> -ServiceStoppedAcknowledgement [-Sqlite3Path <sqlite3>] [-DryRun]'
    Write-Host 'Stop SpeakLoop first. This script checkpoints, copies, hashes, and reopens the backup; it never deletes source data.'
    exit 0
}

$ErrorActionPreference = 'Stop'
if (-not $ServiceStoppedAcknowledgement) { throw 'Refusing backup until the operator confirms SpeakLoop is stopped with -ServiceStoppedAcknowledgement.' }
if ([string]::IsNullOrWhiteSpace($DatabasePath) -or [string]::IsNullOrWhiteSpace($DestinationDirectory)) {
    throw 'DatabasePath and DestinationDirectory are required.'
}
$source = (Resolve-Path -LiteralPath $DatabasePath -ErrorAction Stop).Path
if (-not (Test-Path -LiteralPath $source -PathType Leaf)) { throw 'DatabasePath must be a database file.' }
$sourceDirectory = (Resolve-Path -LiteralPath (Split-Path -Parent $source) -ErrorAction Stop).Path
$destination = [IO.Path]::GetFullPath($DestinationDirectory)
if (Test-Path -LiteralPath $destination -PathType Leaf) { throw 'DestinationDirectory must be a directory, not a file.' }
if ([string]::Equals($destination.TrimEnd('\'), $source.TrimEnd('\'), [StringComparison]::OrdinalIgnoreCase)) {
    throw 'DestinationDirectory must not resolve to the source database file.'
}
if ([string]::Equals($destination.TrimEnd('\'), $sourceDirectory.TrimEnd('\'), [StringComparison]::OrdinalIgnoreCase)) {
    throw 'DestinationDirectory must not be the source database directory.'
}
$timestamp = [DateTime]::UtcNow.ToString('yyyyMMddTHHmmssZ')
$backupName = "oral-practice-$timestamp-$([Guid]::NewGuid().ToString('N')).db"
if ($DryRun) { Write-Host "DRY RUN: checkpoint $source and copy it to $(Join-Path $destination $backupName)"; exit 0 }

New-Item -ItemType Directory -Force -Path $destination | Out-Null
$destination = (Resolve-Path -LiteralPath $destination -ErrorAction Stop).Path
if ([string]::Equals($destination.TrimEnd('\'), $sourceDirectory.TrimEnd('\'), [StringComparison]::OrdinalIgnoreCase)) {
    throw 'DestinationDirectory resolves to the source database directory.'
}
$backupPath = [IO.Path]::GetFullPath((Join-Path $destination $backupName))
if ([string]::Equals($backupPath, $source, [StringComparison]::OrdinalIgnoreCase)) { throw 'Backup target must not be the source database file.' }
if (Test-Path -LiteralPath $backupPath) { throw 'Backup target unexpectedly exists; refusing to overwrite it.' }
$writeProbe = Join-Path $destination (".speakloop-write-probe-$([Guid]::NewGuid().ToString('N')).tmp")
try {
    New-Item -ItemType File -Path $writeProbe -ErrorAction Stop | Out-Null
} finally {
    if (Test-Path -LiteralPath $writeProbe -PathType Leaf) { Remove-Item -LiteralPath $writeProbe -Force -ErrorAction Stop }
}

$sqliteCommand = Get-Command $Sqlite3Path -ErrorAction Stop
$checkpoint = & $sqliteCommand.Source $source 'PRAGMA wal_checkpoint(TRUNCATE);'
if ($LASTEXITCODE -ne 0) { throw 'SQLite checkpoint failed; no backup was made.' }
Copy-Item -LiteralPath $source -Destination $backupPath -ErrorAction Stop
if (-not (Test-Path -LiteralPath $backupPath -PathType Leaf)) { throw 'Backup target was not created.' }
$sourceHash = (Get-FileHash -LiteralPath $source -Algorithm SHA256).Hash
$backupHash = (Get-FileHash -LiteralPath $backupPath -Algorithm SHA256).Hash
if ($sourceHash -ne $backupHash) { throw 'Backup SHA-256 does not match the stopped, checkpointed database.' }
$integrity = & $sqliteCommand.Source $backupPath 'PRAGMA integrity_check;'
if ($LASTEXITCODE -ne 0) { throw 'Backup integrity check failed.' }
if (-not (@($integrity) | ForEach-Object { $_.ToString().Trim() } | Where-Object { $_ -eq 'ok' })) { throw 'Backup integrity check did not return ok.' }
Write-Host "Backup: $backupPath"
Write-Host "SHA-256: $backupHash"
Write-Host "WAL checkpoint (TRUNCATE): $(@($checkpoint) -join '; ')"

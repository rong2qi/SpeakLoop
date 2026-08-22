[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'
$speakLoopRoot = Split-Path -Parent $PSScriptRoot
. (Join-Path $PSScriptRoot 'dev-env.ps1')
$environmentNames = @(
    'SERVER_HOST', 'SERVER_PORT', 'APP_DATABASE_PATH', 'APP_PROVIDER',
    'APP_FAKE_PROVIDER_ENABLED', 'APP_SESSION_RESERVE_FEN',
    'LOCAL_E2E_BASE_URL', 'LOCAL_E2E_TOKEN', 'LOCAL_E2E_SESSION_ID',
    'LOCAL_E2E_WS_PATH', 'LOCAL_E2E_PCM_BASE64'
)
$environmentSnapshots = @{}
foreach ($environmentName in $environmentNames) {
    $existing = Get-Item -LiteralPath "Env:$environmentName" -ErrorAction SilentlyContinue
    $environmentSnapshots[$environmentName] = [PSCustomObject]@{
        Exists = $null -ne $existing
        Value = if ($null -eq $existing) { $null } else { [string]$existing.Value }
    }
}

function Assert-SpeakLoopTempPath([string] $Path) {
    $resolved = [IO.Path]::GetFullPath($Path)
    $tempRoot = [IO.Path]::GetFullPath([IO.Path]::GetTempPath())
    $leaf = Split-Path -Leaf $resolved
    if (-not $resolved.StartsWith($tempRoot, [StringComparison]::OrdinalIgnoreCase) -or -not $leaf.StartsWith('SpeakLoop-local-e2e-', [StringComparison]::Ordinal)) {
        throw "Refusing unsafe temporary path: $resolved"
    }
    return $resolved
}

function Get-FreeLoopbackPort {
    $listener = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, 0)
    try { $listener.Start(); return ([Net.IPEndPoint]$listener.LocalEndpoint).Port } finally { $listener.Stop() }
}

function Invoke-LocalE2eHttp([string] $Method, [string] $Uri, [object] $Body, [string] $Token) {
    $headers = @{}
    if ($Token) { $headers.Authorization = "Bearer $Token" }
    $params = @{ Method = $Method; Uri = $Uri; Headers = $headers; TimeoutSec = 15 }
    if ($null -ne $Body) { $params.ContentType = 'application/json'; $params.Body = ($Body | ConvertTo-Json -Compress) }
    return Invoke-RestMethod @params
}

$runDir = Assert-SpeakLoopTempPath (Join-Path ([IO.Path]::GetTempPath()) ("SpeakLoop-local-e2e-" + [Guid]::NewGuid().ToString('N')))
$serverProcess = $null
$pairingProcess = $null
try {
    New-Item -ItemType Directory -Path $runDir | Out-Null
    $port = Get-FreeLoopbackPort
    $dbPath = Join-Path $runDir 'smoke.db'
    $env:SERVER_HOST = '127.0.0.1'
    $env:SERVER_PORT = "$port"
    $env:APP_DATABASE_PATH = $dbPath
    $env:APP_PROVIDER = 'fake'
    $env:APP_FAKE_PROVIDER_ENABLED = 'true'
    $env:APP_SESSION_RESERVE_FEN = '100'

    & gradle :server:installDist --no-daemon | Out-Host
    if ($LASTEXITCODE -ne 0) { throw 'server installDist failed' }
    $serverBin = Join-Path $speakLoopRoot 'server\build\install\server\bin\server.bat'
    if (-not (Test-Path -LiteralPath $serverBin)) { throw 'server distribution executable was not produced' }

    $pairOut = Join-Path $runDir 'pairing.out'
    $pairErr = Join-Path $runDir 'pairing.err'
    $pairingProcess = Start-Process -FilePath $serverBin -ArgumentList 'pairing-window' -Wait -PassThru -WindowStyle Hidden -RedirectStandardOutput $pairOut -RedirectStandardError $pairErr
    if ($pairingProcess.ExitCode -ne 0) { throw 'pairing-window exited unsuccessfully' }
    $pairText = Get-Content -LiteralPath $pairOut -Raw
    $match = [regex]::Match($pairText, 'SpeakLoop pairing code:\s*(\d{6})')
    if (-not $match.Success) { throw 'pairing-window did not produce a one-time code' }
    $pairCode = $match.Groups[1].Value

    $serverOut = Join-Path $runDir 'server.out'
    $serverErr = Join-Path $runDir 'server.err'
    $serverProcess = Start-Process -FilePath $serverBin -PassThru -WindowStyle Hidden -RedirectStandardOutput $serverOut -RedirectStandardError $serverErr
    $baseUrl = "http://127.0.0.1:$port"
    $health = $null
    $deadline = [DateTime]::UtcNow.AddSeconds(20)
    while ([DateTime]::UtcNow -lt $deadline) {
        try { $health = Invoke-LocalE2eHttp 'GET' "$baseUrl/api/v1/health" $null $null; break } catch { Start-Sleep -Milliseconds 250 }
    }
    if ($null -eq $health -or -not $health.databaseReady) { throw 'health endpoint did not become database-ready' }

    $deviceId = 'local-e2e-device'
    $pair = Invoke-LocalE2eHttp 'POST' "$baseUrl/api/v1/pair" @{ apiVersion = '1.0'; deviceId = $deviceId; displayName = 'Local E2E'; pairingCode = $pairCode } $null
    if (-not $pair.accessToken) { throw 'pair endpoint did not return an access token' }
    $budgetBefore = Invoke-LocalE2eHttp 'GET' "$baseUrl/api/v1/budget" $null $pair.accessToken
    $session = Invoke-LocalE2eHttp 'POST' "$baseUrl/api/v1/session" @{ apiVersion = '1.0'; practiceTopic = @{ type = 'daily'; topicId = 'travel-and-transport'; catalogVersion = 1 } } $pair.accessToken
    if (-not $session.sessionId -or -not $session.controlWsPath) { throw 'session endpoint did not return a WebSocket path' }

    $pcm = New-Object byte[] 3200
    $random = [Security.Cryptography.RandomNumberGenerator]::Create()
    try { $random.GetBytes($pcm) } finally { $random.Dispose() }
    $sentinel = [byte[]]$pcm[0..31]
    $env:LOCAL_E2E_BASE_URL = $baseUrl
    $env:LOCAL_E2E_TOKEN = [string]$pair.accessToken
    $env:LOCAL_E2E_SESSION_ID = [string]$session.sessionId
    $env:LOCAL_E2E_WS_PATH = [string]$session.controlWsPath
    $env:LOCAL_E2E_PCM_BASE64 = [Convert]::ToBase64String($pcm)
    $classes = Join-Path $runDir 'classes'
    New-Item -ItemType Directory -Path $classes | Out-Null
    & javac --release 17 -d $classes (Join-Path $speakLoopRoot 'tools\local-e2e\SmokeWebSocketClient.java')
    if ($LASTEXITCODE -ne 0) { throw 'JDK WebSocket smoke client compilation failed' }
    & java -cp $classes com.fireprogram.speakloop.locale2e.SmokeWebSocketClient
    if ($LASTEXITCODE -ne 0) { throw 'WebSocket smoke client failed' }

    $budgetAfterTurn = Invoke-LocalE2eHttp 'GET' "$baseUrl/api/v1/budget" $null $pair.accessToken
    if (([long]$budgetAfterTurn.committedFen - [long]$budgetBefore.committedFen) -ne 2) { throw 'budget did not charge exactly twice' }
    $closed = Invoke-LocalE2eHttp 'DELETE' "$baseUrl/api/v1/session/$($session.sessionId)" $null $pair.accessToken
    if ([long]$closed.chargedFen -ne 2) { throw 'session close did not report exactly two charged fen' }

    $needleFound = $false
    Get-ChildItem -LiteralPath $runDir -File | Where-Object { $_.Name -match '^smoke\.db(-wal|-shm)?$' } | ForEach-Object {
        $bytes = [IO.File]::ReadAllBytes($_.FullName)
        for ($i = 0; $i -le $bytes.Length - $sentinel.Length; $i++) {
            $matches = $true
            for ($j = 0; $j -lt $sentinel.Length; $j++) { if ($bytes[$i + $j] -ne $sentinel[$j]) { $matches = $false; break } }
            if ($matches) { $needleFound = $true; break }
        }
    }
    if ($needleFound) { throw 'high-entropy PCM sentinel was found in SQLite data/WAL/SHM' }
    Write-Output (ConvertTo-Json -Compress @{ status = 'PASS'; smoke = 'local-process'; committedFen = 2; websocket = 'conversation-scripted-ack'; storageSentinel = 'absent' })
}
catch {
    Write-Error ("LOCAL_E2E_FAIL: " + $_.Exception.Message)
    exit 1
}
finally {
    if ($serverProcess -and -not $serverProcess.HasExited) {
        # server.bat owns a Java child on Windows, so terminate only this known PID tree.
        & "$env:SystemRoot\System32\taskkill.exe" /PID $serverProcess.Id /T /F | Out-Null
        Wait-Process -Id $serverProcess.Id -Timeout 5 -ErrorAction SilentlyContinue
    }
    if ($runDir -and (Test-Path -LiteralPath $runDir)) {
        $safeRunDir = Assert-SpeakLoopTempPath $runDir
        Remove-Item -LiteralPath $safeRunDir -Recurse -Force -ErrorAction SilentlyContinue
    }
    foreach ($environmentName in $environmentNames) {
        $snapshot = $environmentSnapshots[$environmentName]
        if ($snapshot.Exists) {
            Set-Item -LiteralPath "Env:$environmentName" -Value $snapshot.Value
        } else {
            Remove-Item -LiteralPath "Env:$environmentName" -ErrorAction SilentlyContinue
        }
    }
}

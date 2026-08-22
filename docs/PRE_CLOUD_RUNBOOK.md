# SpeakLoop pre-cloud runbook

This runbook prepares a single-user server and signed Android build. **STOP: do not deploy to any cloud account from this repository without the user's explicit authorization.** The official provider path remains a privacy and integration gate, not a completed deployment path.

## Current boundary

The repository can build a local distribution and a verified Docker-compatible `linux/amd64` image archive without a Docker daemon. This environment still has no container runtime, physical Android device/emulator, personal signing key, or approved official provider credentials. Container load/start/health/restart and device acceptance tests are therefore documented below but are not claimed as executed.

`fake` is a local-only test provider. The compose and image defaults select an unavailable official-provider port and set `APP_FAKE_PROVIDER_ENABLED=false`; `/api/v1/health` is healthy only when both SQLite and the selected provider are ready. Do not change a production `.env` to select fake.

## Official-provider pin and hard stop

The intended production topology is pinned, not interchangeable: `APP_PROVIDER=alibaba` is Qwen Realtime dialogue only; `APP_ASSESSMENT_PROVIDER=tencent_soe_n` is Tencent SOE-N scripted and weekly assessment only. A weekly run contains 15 fixed assessment slices (five reading plus ten free-speech slices), so the approved pricing evidence must cover all 15 assessment calls, not a single aggregate call.

Official transports are code-installed but are **zero-outbound by default**. A dial is impossible until all gates pass: privacy/terms/pricing/evaluation approvals, credentials, explicit activation, exact allowlisted endpoint and model, explicit false retention flags, server-owned fixed worst-case price, and evidence SHA-256 with approved **200 dialogue + 50 assessment** media-path samples. A missing gate is a zero-outbound, not-ready condition—not a reason to substitute fake or another provider. Do not run a real-provider smoke test or deploy while any gate remains incomplete.

Provider liability is fail-closed. An `UNCERTAIN` outbound liability remains reserved and cannot be automatically released. The offline `server liability inspect` / `server liability reconcile` CLI is the only reconciliation surface; no HTTP admin route exists. It never constructs a provider, connects to a provider, migrates, or creates a database. Pairing is intentionally not part of this offline process lock.

### Offline liability reconciliation

Stop the HTTP service first, then run the CLI as the **same service account** so it shares the same `java.io.tmpdir` lock domain. Set `APP_DATABASE_PATH` to an absolute, already-existing regular database file. Stable database identity or the lock must be available; otherwise the CLI fails closed. Clear and do not pass `ALIBABA_API_KEY`, `TENCENT_SECRET_ID`, or `TENCENT_SECRET_KEY`.

`inspect` accepts only strict JSON on stdin: `{"version":1,"limit":1}` with optional `after`, and returns content-free opaque IDs, fixed cost, state and pagination. Use it only in a restricted terminal or ACL-protected request/output files. `reconcile` accepts one UTF-8 JSON document of at most 4 KiB on stdin; its confirmation must exactly match the requested action/session/request. Never put IDs, action, or approval ID in argv or logs. Its stdout contains only a status.

Before `CONFIRMED_BILLED` or `CONFIRMED_NOT_BILLED`, preserve supplier billing evidence and an approval ID in the change record. Identical input is idempotent; conflicting replay is refused. Exit codes are: `0` applied/already applied, `64` invalid invocation/input or secrets present, `66` unsafe/missing identity target, `69` refused policy outcome, `70` unexpected failure, `74` invalid database/schema, and `75` busy lock.

Windows PowerShell (restricted files; do not echo JSON):

```powershell
$env:APP_DATABASE_PATH = 'C:\secure-data\speakloop.db' # absolute, existing file
Remove-Item Env:\ALIBABA_API_KEY,Env:\TENCENT_SECRET_ID,Env:\TENCENT_SECRET_KEY -ErrorAction SilentlyContinue
$cli = 'C:\opt\speakloop\server\bin\server.bat' # operator-installed distribution
$result = Start-Process -FilePath $cli -ArgumentList 'liability','reconcile' -NoNewWindow -Wait -PassThru `
  -RedirectStandardInput C:\secure\request.json -RedirectStandardOutput C:\secure\response.json
if ($result.ExitCode -ne 0) { throw "Reconciliation failed with exit code $($result.ExitCode)" }
```

Linux:

```sh
server liability reconcile < /secure/request.json > /secure/response.json
```

Back up the database and supplier evidence before reconciliation; retain the approved audit record, then securely remove restricted request/response files under the host retention policy.

## Local build and verification

From the repository root on Windows PowerShell 5.1:

```powershell
. .\scripts\dev-env.ps1
gradle :server:installDist --no-daemon
gradle :shared:contract:test :server:test :androidApp:testLocalQaUnitTest :androidApp:assembleLocalQa :androidApp:compileLocalDebugAndroidTestKotlin :androidApp:compileProdReleaseKotlin --rerun-tasks --no-daemon
powershell -ExecutionPolicy Bypass -File .\scripts\local-e2e.ps1
```

The server distribution is `server\build\install\server`. Local fake execution is only a transport/privacy test and always returns `ABSTAINED` for pronunciation.

Before personal signing material is available, the full R8/resource-shrunk production APK pipeline can be proven independently:

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\verify-unsigned-release.ps1
```

This refuses all `SPEAKLOOP_KEYSTORE_*` inputs, builds `androidApp-prod-release-unsigned.apk`, proves that it is unsigned, zip-aligned, non-debuggable, cleartext-disabled, backup-disabled, package/version/SDK-correct, and contains the production HTTPS endpoint rather than the local cleartext endpoint. It is a signing precursor only: do not distribute or install it as the requested personal release.

## Container build and health

The primary release artifact is built daemonlessly with Jib 3.5.4 from a digest-pinned Temurin Alpine base. It is deterministic (`creationTime=EPOCH`), targets `linux/amd64`, runs as `10001:10001`, and bakes in no provider credentials. Jib is currently incompatible with this project's Gradle configuration cache, so the checked-in script deliberately uses `--no-configuration-cache`.

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\build-container-archive.ps1
```

The script builds and then structurally verifies `artifacts\container\speakloop-server-0.1.0.tar`, its image digest/ID, tag, platform, non-root user, entry point, exposed port, fail-closed provider defaults, credential-free image environment, and `/data` permissions. It writes `speakloop-server-0.1.0.tar.sha256`; it never loads, pushes, runs, or deploys the image. Use `-VerifyOnly` to recheck an existing archive.

On the chosen Docker host:

1. Copy the archive plus `.digest`, `.id`, and `.tar.sha256` over an authenticated channel and verify the SHA-256 before loading.
2. Load it with `docker load --input artifacts\container\speakloop-server-0.1.0.tar`, then confirm the loaded tag is exactly `speakloop-server:0.1.0`.
3. Copy `.env.example` to a host-local `.env`; it is ignored by Git.
4. Inject official-provider credentials using the deployment secret manager or host-owned `.env` with restricted permissions. Never put them in an image, command line, log, or evidence bundle.
5. Do **not** enable a provider merely by filling `.env`. The dual provider pins, privacy/terms/pricing approvals, credentials, explicit activation, exact endpoint/model, evidence digest, fixed per-operation pricing (including 15 weekly assessment slices), and 200+50 spike approval are all required. The adapter validates the conjunction again immediately before every dial.
6. Start the already-loaded image without rebuilding, only after the external gates are approved:

```powershell
docker compose up -d --no-build
docker compose ps
docker compose logs --tail 100 speakloop-server
```

The Compose health check uses the Alpine base's `/bin/busybox wget` to fetch `/api/v1/health` and requires JSON `"ready":true`. The runtime runs as numeric user/group `10001:10001`. Compose uses a read-only root filesystem, `/tmp` tmpfs, dropped Linux capabilities and `no-new-privileges`. Persistent SQLite is only in the named `/data` volume; restrict host/volume access to the service operator. Until a Docker-capable host executes load, start, ready health, restart/persistence and stopped backup/restore, the archive is a verified build artifact—not a running-container acceptance result.

Pairing is closed by default. Open it only at the server console with the documented five-minute CLI command, pair one device, and verify `/api/v1/health` plus authenticated `/api/v1/budget`. Never log pairing codes, bearer tokens, user utterances, transcripts, PCM, or provider payloads. Configure your platform log retention and redaction accordingly.

## Secret lifecycle

Store `ALIBABA_*` or `TENCENT_*` values in a secret manager or an operator-readable file outside source control. Rotate by adding the new provider secret, restarting after a health check, validating a deliberately non-sensitive smoke turn under the approved privacy policy, then revoking the old secret. Rotation/rollback events must record an operator and time but no secret values.

## SQLite backup and restore

SQLite backup must be a stopped-service operation:

1. `docker compose stop speakloop-server`; confirm no server process retains the volume.
2. Run `scripts\sqlite-backup.ps1` with `-ServiceStoppedAcknowledgement` and a trusted `sqlite3` CLI. It refuses a source-overlapping or pre-existing target, proves the destination is writable with a uniquely named temporary file, issues `wal_checkpoint(TRUNCATE)`, copies without overwriting, compares SHA-256, and requires `PRAGMA integrity_check` to return `ok` on the copy.
3. Copy the resulting backup and SHA-256 to two encrypted, access-controlled offline locations.
4. To restore, keep the service stopped, preserve the damaged database for forensics, replace the volume database with the verified copy while retaining the correct `speakloop` ownership, then start and check health. Pairing/device authorization recovery must be tested before relying on the restore.

Never copy a live `.db` while its WAL may contain transactions. Do not delete the original during backup or restore.

## Upgrade and rollback

Before an upgrade, capture `scripts\precloud-evidence.ps1 -RunVerification -RunDependencyReports`, take a stopped-service backup, record the image digest, and verify the exact signed APK certificate fingerprint. Without `-RunVerification`, its XML section is explicitly a fixed-root snapshot and is not current test evidence. Upgrade one component at a time: container image first, then the Android app on a test device. Confirm health, pairing behavior, budget persistence and a non-sensitive smoke flow.

For rollback, stop the new container, start the prior image digest against the preserved volume only if its migration compatibility is established, and restore the pre-upgrade backup if needed. Do not roll back blindly after an irreversible data migration.

## Personal APK signing

The project does not generate keys. Keep the keystore offline in two encrypted backups, retain its alias/password separately, and restrict access to the app owner. Set these process environment variables only in the signing shell: `SPEAKLOOP_KEYSTORE_FILE` (absolute existing path), `SPEAKLOOP_KEYSTORE_PASSWORD`, `SPEAKLOOP_KEY_ALIAS`, `SPEAKLOOP_KEY_PASSWORD`; optionally set HTTPS `SPEAKLOOP_PROD_BASE_URL`.

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\build-personal-release.ps1
```

The script builds `personalRelease`, verifies it with `apksigner`, prints the APK SHA-256 and certificate output, and never prints passwords or creates/replaces a key. Before distribution, install the signed build over the prior signed build on a physical device to prove the upgrade path; a changed certificate requires uninstall/reinstall and loses local app data.

## Release gates and external blockers

See [RELEASE_EVIDENCE.md](RELEASE_EVIDENCE.md) for the acceptance matrix. Actual cloud deployment is intentionally the final STOP gate and needs separate explicit authorization.

# SpeakLoop release evidence and acceptance matrix

This is a release checklist, not evidence that unexecuted checks passed. Use `scripts\precloud-evidence.ps1` to capture hashes, versions, Git status (including an untracked-file warning), copied test XML, and Docker/ADB availability without copying secrets. It does not generate or claim an SBOM.

| Gate | Required evidence | Current repository status | External blocker / owner |
| --- | --- | --- | --- |
| Kotlin/server/unit build | Recorded Gradle command and passing output | Repository automation exists | Run on release machine |
| Local server transport smoke | `scripts\local-e2e.ps1` PASS output | Implemented | Re-run after release candidate |
| Android 15, 16, 17 | Install, microphone, encrypted history/delete, lifecycle, upgrade tests | Not executed | Physical devices/emulators required |
| Accessibility | TalkBack focus/order/labels and 200% font screenshots | Not executed | Physical-device accessibility review |
| Android platform behavior | AudioManager focus loss/recovery, Keystore invalidation, notification permission/reminders, rotation/process death | Some unit/compile coverage only | Physical-device tests |
| Unsigned production precursor | Full `assembleProdRelease` including R8/lint/resource shrinking; unsigned rejection; zip alignment; package/version/SDK and production manifest/endpoint checks; APK SHA-256 | `verify-unsigned-release.ps1` implemented; this is not a distributable signed APK | Re-run on release candidate |
| Personal APK | `apksigner verify --print-certs`, APK SHA-256, prior-version upgrade installation | Build script implemented; no key provided | User-owned keystore and device |
| Container archive | Jib build log; tar SHA-256; image digest/ID; exact tag; `linux/amd64`; non-root entrypoint/port/default-gate verification | Daemonless archive build and structural verifier implemented; archive can be evidence-bound without Docker | Re-run on release candidate |
| Running container | Authenticated transfer, `docker load`, Compose up with `--no-build`, health `ready:true`, restart/persistence, stopped backup/restore | Docker unavailable here; no runtime acceptance is claimed | Docker-capable host |
| Database recovery | `sqlite-backup.ps1` SHA-256 + `integrity_check`, restore rehearsal | Script implemented | Trusted sqlite3 and deployment host |
| Official-provider pins | `APP_PROVIDER=alibaba` for Qwen dialogue and `APP_ASSESSMENT_PROVIDER=tencent_soe_n` for SOE-N scripted/weekly assessment, both independently pinned | Concrete adapters are installed but fail closed before DNS/dial unless every approval, credential, exact endpoint/model, fixed cost, retention flag and sample-evidence gate passes | Approved provider evidence and controlled real-media contract validation |
| Official provider | Privacy/terms/pricing approval, credentials, explicit activation, adapter contract validation, approved 200 dialogue + 50 assessment media-path spike; pricing evidence covers all 15 weekly assessment slices | Explicitly blocked; fake cannot score pronunciation and is never a deployment fallback | User approval, provider account, credentials and real-media test set |
| Provider liability | Stopped HTTP service, same service account/`java.io.tmpdir` lock domain, absolute existing `APP_DATABASE_PATH`, restricted stdin/stdout artifacts, supplier billing evidence and audited approval ID; record CLI exit status | Offline `server liability inspect\|reconcile` CLI exists; no HTTP admin route. Its existence is **not** evidence that any reconciliation was executed or approved | Operator must retain approved billing/audit evidence and perform the runbook procedure |
| Privacy/logging | No raw audio/transcript/provider payload in host logs; secret rotation evidence | Runbook requirements defined | Operator review |
| Dependencies/licenses | Dependency report and third-party license/notice review | Script can emit reports; no SBOM/license attestation | Release owner/legal review |
| Public source publication | Exact publishable-file audit, credential/path/link scan, source inventory, chosen license, configured public remote, committed revision and successful push | `public-release-audit.ps1` audits without committing or pushing; remote and Git identity are not configured | User must choose/provide public remote, repository visibility/license and Git credentials; execute only after all product gates finish |
| Cloud deployment | Approved target, account access, host/network/backup monitoring, explicit go-ahead | **STOP — not authorized or performed** | User |

## Evidence bundle command

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\precloud-evidence.ps1 -RunDependencyReports
```

Add `-RunVerification` only when the release machine is ready to run the full Gradle verification command, including the production-release Kotlin compilation gate, the real local-process conversation→scripted smoke, and the daemonless Jib archive build/verification. With that switch, only XML files in the three fixed report roots whose timestamps are at or after the recorded verification start are accepted; otherwise the script fails closed. Eligible XML files are copied into the bundle and individually hashed. The smoke and container-build logs, parsed PASS contracts, archive SHA-256, image digest/ID and small container metadata files are stored in the same evidence bundle; the roughly 90 MB tar itself remains in `artifacts\container` and is referenced by hash. Without `-RunVerification`, the XML and container sections are explicitly non-current snapshots. This compilation gate does not produce or sign a production APK, load/run a container, or deploy anything; personal signing and container-host acceptance remain separate. Review the generated `git-status.txt`: untracked files are warnings because they are outside ordinary Git diffs.

Every bundle includes UTF-8-no-BOM `source-inventory.txt`, built deterministically from `git ls-files --cached --others --exclude-standard`: relative paths, byte lengths, and SHA-256 values are sorted and rechecked after verification, smoke, dependency reporting, and distribution hashing. `manifest.txt` records the `HEAD`/tree when available (or `NONE`), the inventory count/hash, and hashes for copied evidence inputs. `bundle-files.sha256` is a sorted SHA-256 seal of every bundle file except itself. These are integrity and provenance aids only: they are neither a Git commit nor a signature, and do not attest that a release was approved, signed, or deployed.

`-RunVerification` is strictly local verification. It neither enables a provider nor sends a real-provider request, performs liability reconciliation, deploys a cloud container, or turns an `UNCERTAIN` liability into releasable budget.

Before the final public push, run `scripts\public-release-audit.ps1`, review all untracked files, choose an explicit repository license, configure the intended **public** remote and Git identity, then bind the final evidence bundle to the committed revision. The audit deliberately does not commit, alter visibility, authenticate, or push. Public publication is authorized only after the requested signed APK and remaining acceptance gates are complete; it is separate from and does not authorize cloud deployment.

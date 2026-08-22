# SpeakLoop 美音教练

SpeakLoop 是一个面向单用户的 Android 美音口语练习产品，配套 Kotlin/Ktor 后端。它覆盖自然对话、冻结短句重说、15 分钟阶段练习、每周 5 段朗读 + 10 段自由说评测、加密学习历史、20 秒临时原音与显式加密收藏、预算硬闸和离线复习。

仓库当前是“本地预云候选”，不是已部署服务：不会自行创建签名密钥，不包含供应商凭据，未执行真实供应商媒体请求，也未执行云部署。

## 主要安全边界

- 麦克风仅在前台和明确 turn-ready 后启动；生命周期、超时、取消和错误路径同步停麦并清零原始 PCM。
- 未收藏原音具有绝对 20 秒生命周期；收藏使用 Android Keystore/AES-GCM，认证完成后才允许播放。
- 服务端不持久化 PCM、参考句、转写或供应商 payload；SQLite 成本责任账本仅保存内容无关的 opaque ID 和金额状态。
- 对话固定使用 Alibaba Qwen Realtime 适配器，脚本/周测固定使用 Tencent SOE-N 适配器。默认样例缺少激活、审批、凭据与 200+50 媒体 spike，因此两者在 DNS/dial 前 fail closed；fake 仅限本地测试且永远返回 `ABSTAINED`。
- 月预算上限为人民币 200 元（20,000 分）；已出站但计费不确定的调用保持 `UNCERTAIN`，只能通过停服后的审计 CLI 对账。

## 工程结构

- `shared/contract`：版本化 HTTP/WebSocket 合同与序列化验证。
- `server`：Ktor API、SQLite 预算/成本责任、双供应商适配、周测实时流式评测。
- `androidApp`：Jetpack Compose、录音/播放生命周期、加密 Room 数据、练习与周测状态机。
- `scripts`：固定工具链、本地 E2E、APK/容器制品验证、备份和预云证据封存。
- `docs`：PRD、AI/隐私合同、运行与发布门。

## 本地验证

在 Windows PowerShell 5.1 的仓库根目录运行：

```powershell
. .\scripts\dev-env.ps1
gradle :shared:contract:test :server:test :androidApp:testLocalQaUnitTest `
  :androidApp:assembleLocalQa :androidApp:compileLocalDebugAndroidTestKotlin `
  :androidApp:compileProdReleaseKotlin --rerun-tasks --no-daemon
powershell -ExecutionPolicy Bypass -File .\scripts\local-e2e.ps1
```

本地 fake smoke 在同一 WebSocket/session 内完成 CONVERSATION → SCRIPTED、精确 ACK、预算扣减和 SQLite/WAL/SHM 内容哨兵扫描，不会访问官方供应商。

## Android 制品

`localQa` 用于本地调试。无签名材料时，可以完整验证经过 R8/lint/资源压缩的 production 前置包：

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\verify-unsigned-release.ps1
```

它明确证明产物未签名，不能分发。个人 release 需要用户已有的 keystore 和四个 `SPEAKLOOP_KEYSTORE_*` 环境变量：

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\build-personal-release.ps1
```

脚本不会创建或替换密钥；签名后仍必须在 Android 15/16/17 设备上完成覆盖安装、麦克风、TalkBack、200% 字体、Keystore、通知、音频焦点和进程死亡验收。

## 容器制品

无需 Docker daemon 即可生成并结构化验证 `linux/amd64`、非 root 的 Docker archive：

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\build-container-archive.ps1
```

脚本不会 load、push、run 或 deploy。后续必须在 Docker 主机按 [预云运行手册](docs/PRE_CLOUD_RUNBOOK.md)验证加载、health、重启持久化以及停服备份/恢复。

## 证据与公开发布

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\precloud-evidence.ps1 `
  -RunVerification -RunDependencyReports
powershell -ExecutionPolicy Bypass -File .\scripts\public-release-audit.ps1
```

证据包会绑定完整源码 inventory、测试 XML、smoke、APK/容器元数据和 SHA-256 seal。公开推送前仍需选择许可证、配置目标 public remote/Git 身份，并确认签名 APK 与外部设备/供应商门已经完成。公开源码不等同于云部署授权；云部署始终是独立 STOP 门。

## License

当前仓库尚未包含 `LICENSE` 文件。在所有者明确选择许可证前，公开可见不代表授予复制、修改或再分发权利。

完整接受矩阵见 [RELEASE_EVIDENCE.md](docs/RELEASE_EVIDENCE.md)，产品/隐私细节见 `docs/`。

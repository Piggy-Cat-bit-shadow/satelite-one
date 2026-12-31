<div align="center">

<img src="assets/android/ic_launcher-web.png" width="110" alt="Jiejiebox" />

# Jiejiebox

Android 7.0+ · v0.5.10 · Kotlin + Jetpack Compose

</div>

Android 上的**单内核** sing-box 客户端 —— 只服务
[Piggy-Cat-bit-shadow/sing-box](https://github.com/Piggy-Cat-bit-shadow/sing-box)（默认分支
`testing`）。APK 里的 `libbox.aar` 在构建时由该仓库现场编译并打包，不存在第二个内核，
也没有内核选择器或运行时动态切换。

UI 采用「航空航天玻璃 + 任务控制台」设计语言：深空底色、玻璃拟态卡片、环境光晕、
马卡龙主题色、状态驱动 Hero、遥测仪表网格与底部玻璃 dock。

<div align="center">

<img src="assets/app.jpg" width="300" alt="应用截图" />

</div>

## 功能

### 内核（唯一）

- **自定义 sing-box 内核**：进程内 `libbox.aar`（sing-ffi，arm64-v8a / x86_64 两 ABI），通过
  `CommandServer` / `CommandClient` 本地套接字完成热切换、测速、日志、连接列表与流量统计，
  全程无需重启内核
- **来源可追溯**：`app/build.gradle.kts` 在构建时注入内核仓库 / 分支 / commit / 构建时间，
  首页内核卡与「设置 → 关于」直接显示
- **不裁剪内核**：客户端 UI 可以删功能，但核心协议与能力（MASQUE、Naive、Hysteria2、TUIC、
  VLESS、Trojan、Shadowsocks、AnyTLS、Reality、DNS、TUN、route、rule-set…）保持原样，
  Android 侧的裁剪与通用核心能力完全解耦

### 订阅

- **多格式导入**：Clash YAML / 分享链接（ss·vmess·vless·trojan·hysteria2·tuic·anytls…）/ Base64 自动嗅探
- **导入体验**：URL（使用 `sing-box/1.15.0` UA，解析 `subscription-userinfo`）/ 文本导入，
  进行中显示进度条且可取消，失败原因在对话框内直接展示并保留输入
- **流量与到期**：`Subscription-Userinfo` 的 upload / download / total / expire 按订阅分别保存，
  首页与订阅页显示已用 / 剩余 / 总量与到期日；缺 header、缺 total、缺 expire 或格式异常时优雅降级
- **自动更新**：WorkManager 定时拉取（1/6/12/24h），运行中热重载
- **Mix 多订阅合池**：手动勾选要合并的订阅，节点合并为单一池并标注来源

### 节点

- 分组、节点、延迟、当前选择、搜索、排序、网格/列表布局
- **URL Test** 走内核的 urltest 组；断连状态下用无 TUN 的 headless 内核完成测速

### 平台能力

- **VPN / TUN**：`VpnService` + libbox `openTun`，节点服务器 IP 自动排除出路由防止回环
- **分应用代理**：白名单 / 黑名单，经 `OverrideOptions` 热应用
- **平台事实桥（`PlatformFacts`）**：App 只上报原始 Android 事实 —— `onTrimMemory`
  的原始 level、App 前后台、屏幕开关、`USER_PRESENT` —— 交给内核的共享移动策略决定
  动作。App 侧不做 level 映射、不做阈值、不 trim、不 reconnect、不 pause：
  熄屏/Doze/内存压力下的行为由内核决定，Android 只负责如实报告。
  旧的 `ACTION_DEVICE_IDLE_MODE_CHANGED → core.pause()/wake()` 驱动已退休
  （两套状态机写同一个 device 状态会互相打架）。
- **网络切换**：`DefaultNetworkMonitor` 跟踪物理网络，Wi-Fi ↔ 蜂窝切换后内核自动重连
- **通知与快捷磁贴**：常驻通知显示实时上下行，磁贴一键连接/断开
- **实时流量**：`CommandClient` 的 `Status`（1s 间隔）提供上下行速率与本次内核生命周期累计值
- **流量统计的可用性边界**：统计来自内核的 `trafficcontrol.Manager`。libbox 客户端
  **不需要**配置 `clash_api`：内核在 `needClashAPI || needAPIService ||
  PlatformLogWriter != nil` 时创建它，而 libbox 恒满足最后一条（`daemon/instance.go`
  在 `StartedService.newInstance` 里无条件传 `PlatformLogWriter: s`）。本客户端因此
  不写 `clash_api`，也**绝不**配置 `external_controller`：那会真的开出一个控制端口。
  用户直接导入的原始 sing-box JSON 则**逐字节透传、不做任何注入**；若内核报告没有
  统计，App 显示"统计不可用"而不是伪装成 `0 kB/s` —— 未知 ≠ 0。

## 架构

```
UI (Compose)
   ↓
AppViewModel / *ViewModel
   ↓
BoxService (CoreHost)  ←→  VPNService / ProxyService
   ↓
SingBoxCore  ──────────►  io.nekohasekai.libbox.CommandServer
   ↓
libbox.aar
   ↓
Piggy-Cat-bit-shadow/sing-box  (branch: testing)
```

```
app/src/main/java/com/interstellar/proxy/
├── MainActivity.kt
├── core/                  # 内核层：只有 SingBoxCore
│   ├── SingBoxCore.kt     #   libbox CommandServer + CommandServerHandler
│   ├── ProxyCore.kt       #   ProxyCore / CoreOverrides / CoreHost
│   ├── CoreGroup.kt       #   UI 用的中性 outbound 分组 DTO
│   └── AppLog.kt
├── bg/                    # 服务层（移植自 sing-box-for-android 最小集）
│   ├── BoxService.kt      #   启停编排、通知、统一的幂等 core 释放
│   ├── PlatformFacts.kt   #   Android 事实 → 内核（会话令牌 + 串行投递 + drain）
│   ├── VPNService.kt      #   VpnService，把 tun fd 交给 libbox
│   ├── ProxyService.kt    #   无 TUN 的 headless 内核（断连测速用）
│   ├── PlatformInterfaceWrapper.kt
│   ├── DefaultNetworkMonitor.kt / DefaultNetworkListener.kt
│   ├── LocalResolver.kt
│   └── ServiceNotification.kt
├── data/
│   ├── ConfigStore.kt / Settings.kt / UpdateWorker.kt
│   ├── SubscriptionRepository.kt
│   ├── config/MinimalConfigBuilder.kt # 最小 sing-box JSON 生成
│   ├── subscription/                  # Clash YAML / 分享链接 / sing-box JSON 解析
│   └── net/                           # 订阅抓取、更新检查
└── ui/                    # Compose 页面、组件、主题
```

## 构建

### 1. 内核：`libbox.aar`

内核由上游仓库现场编译，`app/libs/libbox.aar` 不入库（见 `.gitignore`）。

```bash
git clone --branch testing https://github.com/Piggy-Cat-bit-shadow/sing-box /tmp/sing-box
cd /tmp/sing-box
# sing-ffi 调用固定版本的 kotlinc 编译生成的 Kotlin 绑定；Go 工具来自 go.mod 的
# `tool github.com/sagernet/sing-ffi/cmd/sing-ffi`，由 `go tool sing-ffi` 解析。
# version 由内核 release/JIEJIE_VERSION 决定（当前 0.1.63，需与 app 的 versionName
# 一致），commit 由当前 checkout 决定。
go run ./cmd/internal/build_libbox -target android -platform android/arm64 -android-variant main
# 每个 target 构建都会覆盖 <root>/_libbox_build/libbox.aar；先保存 arm64 的 AAR 与 provenance。
AAR_ARM="$(bash <app>/.github/scripts/resolve_libbox_aar.sh "$PWD")"
cp "$AAR_ARM" /tmp/libbox-arm64.aar
cp libbox.provenance /tmp/libbox-arm64.provenance
go run ./cmd/internal/build_libbox -target android -platform android/amd64 -android-variant main
AAR_X86="$(bash <app>/.github/scripts/resolve_libbox_aar.sh "$PWD")"
# 合并为 Satelite 的单 AAR（arm64 全部条目 + x86_64 的 jni/x86_64/libbox.so），
# 并校验两次构建的 commit/version/tags 一致；不一致会 fail-closed。
python3 <app>/.github/scripts/merge_libbox_aar.py \
  --arm64-aar /tmp/libbox-arm64.aar \
  --arm64-provenance /tmp/libbox-arm64.provenance \
  --x86_64-aar "$AAR_X86" \
  --x86_64-provenance libbox.provenance \
  --output-aar <app>/app/libs/libbox.aar \
  --output-provenance <app>/app/libs/libbox.provenance
# 门禁：provenance commit 必须等于 <coreCommit>，version 必须等于
# version.properties 的 versionName，且两个 ABI 的 jni/<abi>/libbox.so 都在 AAR 里。
python3 <app>/.github/scripts/check_core_provenance.py \
  <app>/app/libs/libbox.aar <app>/app/libs/libbox.provenance <coreCommit>
```

工具链要求（以 `cmd/internal/build_libbox` 与 `build_shared/sdk.go` 为准）：

| 项目 | 版本 |
|---|---|
| Go | 内核 `go.mod` 的 `toolchain` 版本（当前 **1.27.5**；与两个 CI workflow 的 `GO_VERSION` 一致，构建前校验实际 `go env GOVERSION`） |
| JDK | **openjdk 17**（`checkJavaVersion()` 硬性校验） |
| Android NDK | `28.0.13004108`（`findNDK()` 固定） |
| Kotlin 编译器 | `2.4.10`（`kotlin-compiler-2.4.10.zip`，SHA-256 `473dd66c7a3ef4b182065b3da670466c1bf2773a9dbb0ed8b33a39fe9d4f876d`） |
| sing-ffi | `go.mod` 的 `tool` 指令（`go tool sing-ffi`，无需额外绑定工具） |

`build_libbox` 默认 `-android-variant all` 还会产出 `libbox-legacy.aar`（API 21，无 naive
outbound）。本 app `minSdk 24`，只需要 `libbox.aar`；CI 用 `-android-variant main` 并按
arm64-v8a / x86_64 两个 target 构建后合并。

### 2. APK

```bash
./gradlew :app:testDebugUnitTest     # 单元测试
./gradlew :app:assembleDebug         # app/build/outputs/apk/debug/
./gradlew :app:assembleRelease       # app/build/outputs/apk/release/（按 ABI 分包）
```

构建时注入内核元数据，可用环境变量覆盖：

```bash
CORE_BRANCH=testing \
CORE_COMMIT=$(git -C /tmp/sing-box rev-parse --short=12 HEAD) \
BUILD_DATE=$(date -u +%Y-%m-%dT%H:%M:%SZ) \
./gradlew :app:assembleRelease
```

本地未设置时，Gradle 会尝试从 `../sing-box` 或 `/tmp/sb/sing-box` 读取 revision。

### 3. 签名

签名材料**不入库**。`signing.properties`（已 gitignore）是唯一的开关，而它只影响
"签不签名"，不影响产物类型。三种情况的真实行为（与 `app/build.gradle.kts` 一致）：

| 命令 | 仓库根有 `signing.properties` | 产物 |
|---|---|---|
| `./gradlew :app:assembleRelease` | 否 | **UNSIGNED**（未签名，装不上）。`release` 变体只有在 `signing.properties` 含 `storeFile` 时才挂 `signingConfig`；没有它就没有签名步骤 —— **不存在"回退到 debug 签名"这回事**，`release` 变体从不挂 debug 签名 |
| `./gradlew :app:assembleRelease` | 是 | 用 `signing.properties` 指定的 keystore 正式签名 |
| `./gradlew :app:assembleDebug` | 否 | 由 AGP 默认 debug keystore 签名（applicationId 带 `.debug` 后缀） |
| `./gradlew :app:assembleDebug` | 是 | 同样改用正式签名（`debug { }` 分支也读 `signing.properties`），applicationId 仍带 `.debug` 后缀 |

也就是说：**默认的 `assembleRelease` 产物是未签名的**。要判断手里这个包到底是什么状态，
不要看注释或文件名，用工具实测：

```bash
$HOME/Library/Android/sdk/build-tools/36.0.0/apksigner verify --verbose --print-certs <apk>
```

CI 用同样的方式实测，并把结果写进产物文件名（`...-unsigned-dryrun.apk` /
`...-signed-<tag>.apk`）、`apksigner-verify.txt` 和 `build-info.json` 的
`signature_state` 字段。`signature_state` 的值就是实测结果本身，没有第二个来源：

| `signature_state` | 含义 | 什么产物会测出这个值 |
|---|---|---|
| `unsigned` | apksigner 报 `DOES NOT VERIFY` | 默认的 `assembleRelease`（没有 `signing.properties`） |
| `debug-signed` | 签了名，签名者 DN 含 `CN=Android Debug` | 只有 debug 变体 |
| `signed-by-user` | 签了名，且签名者不是 debug key | 仓库根有 `signing.properties` 的构建 |

CI 通过以下 secrets 注入正式签名材料（只在 `v*` tag push 且 `dry_run != true` 时读取）：

```
INTERSTELLAR_KEYSTORE_B64     base64(interstellar.jks)
INTERSTELLAR_STORE_PASSWORD
INTERSTELLAR_KEY_PASSWORD
```

keystore alias（`satelite-one`）**不是**秘密，因此不走 Secret：它是固定的公开 signing
metadata，版本化在 `release-apk.yml` 的 `env.SIGNING_KEY_ALIAS` 里。把它当成 Secret
会让 GitHub 把普通字符串 `satelite-one` 在日志中一律 mask 成 `***`，并静默丢掉任何
含它的 job output。

## CI

- **Android CI**（`.github/workflows/android-ci.yml`）：checkout app → checkout 自定义内核并构建
  `libbox.aar`（按内核 commit 缓存）→ 单元测试 → `assembleDebug` → 上传 APK。权限只有
  `contents: read`。
- **Release APK**（`.github/workflows/release-apk.yml`）：构建 `libbox.aar` → `assembleRelease`
  → SHA256 校验和 → 上传 artifact。默认权限只有 `contents: read`：
  - `workflow_dispatch` 的 `dry_run` 默认 `true`：**不读签名 secret、不恢复 JKS、不建 Release**，
    artifact 名字明确写着 `unsigned-dryrun`。
  - 分支 push 不会触发本 workflow（只监听 `v*` tag），因此**分支 push 不会自动发布**。
  - 只有推送 `v*` tag（或显式 `dry_run=false` 的 tag 运行）才会进入独立的 `publish` job，
    那是唯一持有 `contents: write` 的地方，且在发布前用 `apksigner` 复测签名 —— 未签名或
    用 debug keystore 签名就拒绝发布。
  - 自动发布与否完全由"有没有推 `v*` tag"决定；不打 tag 就没有 Release。

## 技术要点

- 单内核直连：`BoxService` → `SingBoxCore` → libbox `CommandServer`，没有内核抽象分支
- 断连测速：临时以无 TUN 配置启动 `ProxyService`，测完还原原配置，UI 状态保持「未连接」
- 防环：节点服务器 IP + 国内 DNS 排除出 VPN 路由；`autoDetectInterfaceControl` 里 `protect(fd)`
- 技术栈：Kotlin + Jetpack Compose（Material3）、kotlinx-serialization、kaml、OkHttp、WorkManager

## 已知取舍

- 只支持 sing-box 能跑的协议；Xray / mihomo 独有功能不保留
- `ProxyService`（无 TUN 的 headless 内核）只用于「未连接时测速」，配置里不含 tun inbound

## Roadmap

- [x] 单内核化（只保留自定义 sing-box）
- [x] 订阅自动更新（WorkManager）
- [x] 玻璃控制台 UI 重设计

## 致谢

- [sing-box](https://github.com/SagerNet/sing-box) — 内核与 `experimental/libbox` 接口
- [sing-box-for-android (SFA)](https://github.com/SagerNet/sing-box-for-android) — 服务层移植参考
- [satelite-one](https://github.com/zn0wii/satelite-one) — 本项目 fork 来源与 UI 设计语言

## 许可

见 [LICENSE](LICENSE)。

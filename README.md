# Sync Player

[![License](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)
[![Release](https://img.shields.io/github/v/release/mfreceiver/sync-player?display_name=tag&sort=semver)](https://github.com/mfreceiver/sync-player/releases)

Sync Player 是一个 Android 媒体同步与播放应用：把 SMB / SFTP 服务器上的视频和图片按「同步关系」同步到本地
（外部存储卷加密存放），离线浏览与播放。个人侧载项目——**不上应用商店，只发布签名 APK**。

> English: Sync Player is an Android app that mirrors videos and images from SMB/SFTP shares into
> (optionally encrypted) local storage for offline browsing and playback. Personal project,
> distributed as signed APKs through GitHub Releases. Documentation is written in Chinese.

## 功能

- **数据源**：SMB（jcifs-ng）与 SFTP（sshj）；SSH 主机指纹首次连接确认（TOFU），指纹不符即拒绝连接。
- **同步**：先预览、确认后由前台服务执行；支持下载、删除本地副本、双端删除；远端扫描不完整时不推导任何删除（fail-closed）；可取消，进程重建后可恢复。
- **存储**：内部卷与已登记的外部 SD 卷双卷布局；外部卷内容以 AES-CTR 加密存放。
- **浏览**：文件夹 / 平铺两种模式，按名称、时长、大小排序，按媒体类型 / 未看 / 星级筛选，回收站与撤销。
- **播放**：基于 Media3 / ExoPlayer 的自定义播放器——滑动调节进度 / 音量 / 亮度、长按临时倍速、带缩略图的精细定位、1x / 1.5x / 2x 速度、旋转 / 全屏方向偏好、播放进度记忆、播放队列。
- **图片**：图片查看与缩略图。
- **工具**：增益分析（Gain Analysis）、存储卷管理、元数据重建、调试日志、关于页。
- **安全**：可选的生物识别应用锁、`FLAG_SECURE`、凭据保存在 EncryptedSharedPreferences。

## 系统要求

Android 14（API 34）及以上。

## 安装

从 [Releases](https://github.com/mfreceiver/sync-player/releases) 下载 `sync-player-<version>-<sha>.apk` 与同版本的 `SHA256SUMS`：

```bash
sha256sum -c SHA256SUMS
adb install -r sync-player-<version>-<sha>.apk
```

所有发布包使用同一把发布密钥签名，证书 SHA-256 指纹：

```text
a29cedb9af4ff4bbb80704cf60f476539281a3aeb30d3aa2adbcd660a83b0498
```

校验签名（`apksigner` 在 Android SDK 的 `build-tools/<version>/` 下）：

```bash
apksigner verify --print-certs sync-player-<version>-<sha>.apk
```

签名不同的包无法覆盖安装，需先卸载。

## 构建

需要 Android Studio 自带的 JBR（OpenJDK 25）与 Android SDK；已设置的 `JAVA_HOME` / `ANDROID_HOME` 会被沿用，否则 `scripts/env.sh` 会探测 Android Studio 的常见安装位置。

```bash
git clone https://github.com/mfreceiver/sync-player.git
cd sync-player
echo "sdk.dir=$HOME/Android/Sdk" > local.properties   # 调试构建只需 sdk.dir（改成你的 SDK 路径）
source scripts/env.sh                                 # 解析 JDK / SDK；它要求 local.properties 已存在
./scripts/check.sh        # 全量门禁：编译 → 依赖方向检查 → detekt → 单元测试 → Android Lint
./gradlew assembleDebug   # app/build/outputs/apk/debug/app-debug.apk
```

发布（仅维护者）：`./scripts/release.sh <x.y.z>`——门禁 → 本地签名构建 → annotated tag → push → GitHub Release，流程见 [`docs/release.md`](docs/release.md)。

## 文档

| 文档 | 内容 |
|---|---|
| [`ARCHITECTURE.md`](ARCHITECTURE.md) | 入口职责、依赖分层、同步 / 播放数据流、跨层不变量 |
| [`docs/specs/`](docs/specs/) | 架构、同步引擎、存储与安全、工程约定的权威说明 |
| [`DECISIONS.md`](DECISIONS.md) | 架构决策记录（ADR） |
| [`SMOKE_TESTS.md`](SMOKE_TESTS.md) | 手工冒烟路径 |
| [`docs/release.md`](docs/release.md) | 发版流程、签名凭据链、changelog 规范 |
| [`docs/emulator-media-injection.md`](docs/emulator-media-injection.md) | 用本地模拟器做端到端复现与冒烟 |
| [`AGENTS.md`](AGENTS.md) | 面向 agent / 贡献者的工作规则与安全红线 |

## 许可证

[Apache-2.0](LICENSE)。随包分发的第三方组件及其许可证见 [`NOTICE`](NOTICE)。

安全问题请按 [`SECURITY.md`](SECURITY.md) 私下报告。

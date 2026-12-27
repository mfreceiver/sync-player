# Sync Player

[![License](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)
[![Release](https://img.shields.io/github/v/release/mfreceiver/sync-player?display_name=tag&sort=semver)](https://github.com/mfreceiver/sync-player/releases)

把 SMB 或 SFTP 上的视频和图片同步到 Android，离线浏览和播放。先预览同步变更，再执行。
需要 Android 14+；从 [Releases](https://github.com/mfreceiver/sync-player/releases) 下载签名 APK。
内部卷明文存储，已登记的外部 SD 卷加密存储。

> English: Sync Player syncs videos and images from SMB or SFTP to Android for offline browsing
> and playback. Preview changes before syncing. Android 14+; signed APKs are available on
> [Releases](https://github.com/mfreceiver/sync-player/releases). Internal storage is unencrypted;
> registered external SD volumes are encrypted. Documentation is in Chinese.

## 功能

- **数据源**：SMB（jcifs-ng）与 SFTP（sshj）；SSH 主机指纹首次连接确认（TOFU），指纹不符即拒绝连接。
- **同步**：先预览、确认后由前台服务执行；支持下载、删除本地副本、双端删除；远端扫描不完整时不推导任何删除（fail-closed）；可取消，进程重建后可恢复。
- **存储**：内部卷与已登记的外部 SD 卷双卷布局；外部卷内容以 AES-CTR 加密存放。
- **浏览**：文件夹 / 平铺两种模式，按名称、时长、大小排序，按媒体类型 / 播放状态筛选，回收站与撤销。
- **播放**：基于 Media3 / ExoPlayer 的自定义播放器——滑动调节进度 / 音量 / 亮度、长按临时倍速、1x / 1.5x / 2x 速度、旋转 / 全屏方向偏好、播放进度记忆、播放队列。
- **图片**：图片查看与缩略图。
- **工具**：增益分析（Gain Analysis）、存储卷管理、元数据重建、调试日志、关于页。
- **安全**：可选的生物识别应用锁、凭据保存在 EncryptedSharedPreferences。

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

签名不同的包无法覆盖安装，需先卸载；卸载前请备份需要保留的数据。签名校验和源码构建步骤见
[构建与发版指南](docs/release.md)。

## 第一次使用

1. 安装 APK，添加 SMB 或 SFTP 数据源；SFTP 首次连接时核对主机指纹。
2. 创建同步关系，预览下载与删除项目，确认后开始同步。
3. 同步完成后在浏览页打开媒体，离线浏览或播放。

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

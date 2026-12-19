# 安全策略

## 支持范围

只处理最新 Release（`main` 上最新的 `v<x.y.z>`）中的漏洞报告；旧版本请先升级再报告。

## 报告漏洞

**请不要在公开 Issue 或 Discussion 中披露安全问题。**

使用 GitHub 的私密漏洞报告：仓库页 **Security → Report a vulnerability**
（<https://github.com/mfreceiver/sync-player/security/advisories/new>）。报告只有维护者可见，
修复后再协商公开时间。

报告里请尽量包含：

- 受影响的版本（`v<x.y.z>-<sha>`）与设备 / Android 版本
- 复现步骤，或能说明问题的代码位置
- 实际影响：例如未经解锁读取已同步的媒体、绕过主机指纹校验、凭据泄露
- 是否需要物理接触设备或处于同一局域网

功能建议与普通 bug 请走 [Issues](https://github.com/mfreceiver/sync-player/issues)。

## 设计前提

Sync Player 按个人侧载、单用户场景设计，安全目标是：设备丢失或存储卡被取出后，已同步到外部卷的媒体
不可读；解锁前不展示任何媒体内容；不因远端或网络异常而误删数据。它不是用来抵御已解锁设备上的
其他应用或系统级攻击的。

# 模拟器媒体注入与黑盒复现基建

> 不依赖真实 NAS / 同步服务器，在本地模拟器完成「媒体注入 → 应用内播放 → 黑盒验证/复现」闭环。
> 适用：播放器 UI 回归、崩溃复现、端到端冒烟。本文件是这套流程的权威操作手册。
>
> 约定：`$WORK` 是任意可写的临时工作目录（示例 `export WORK=/tmp/sync-player`）；`adb` / `emulator`
> 取自 Android SDK——先在仓库根目录 `source scripts/env.sh`（它会把 `platform-tools` 加进 PATH）；
> `<avd>` 是本机 AVD 名（`emulator -list-avds` 查看）。

## 架构

```
[模拟器 emulator-5554]                    [宿主机]
  app (SFTP 同步) ──10.0.2.2:2222──▶ 127.0.0.1:2222
  或（10.0.2.2 不通时）
  app (SFTP 同步) ──127.0.0.1:2222──▶ [adb reverse tcp:2222 tcp:2222] ──▶ 127.0.0.1:2222
                                          scripts/dev/sftp-server.py   (paramiko, 路径囚笼)
                                               └──▶ $WORK/sftp-media/  (测试媒体)
```

- `10.0.2.2` 是模拟器访问**宿主 loopback** 的固定别名，无需宿主局域网 IP；服务器只 bind `127.0.0.1`，无局域网暴露。
- `10.0.2.2` 不通时改用 `adb reverse tcp:2222 tcp:2222`，应用里主机填 `127.0.0.1`（同样只经宿主 loopback）。有机器实测即属这种情况，见「已知坑」第 6 条。
- 凭据 `test` / `test123`（本地测试环境专用，写死在脚本常量里）。
- 媒体根与 Host key 路径可用环境变量 `SFTP_TEST_MEDIA` / `SFTP_TEST_HOST_KEY` 覆盖（缺省 `/tmp/sync-player/` 下）。Host key 持久化后指纹稳定，应用 TOFU（首连指纹确认）只需接受一次，重启服务器不变。

## 一次性准备

```bash
export WORK=/tmp/sync-player   # 下文的 $WORK
source scripts/env.sh          # 在仓库根目录执行：解析 JDK / SDK，并把 adb、emulator 加进 PATH

# 1. SFTP 服务器依赖（venv 隔离）
python3 -m venv "$WORK/sftp-venv"
"$WORK/sftp-venv/bin/pip" install "paramiko>=3"

# 2. 测试视频（640x360 横屏 45s，~2.3MB，faststart 便于流式取帧）
mkdir -p "$WORK/sftp-media"
ffmpeg -y -f lavfi -i testsrc2=size=640x360:rate=24:duration=45 \
  -f lavfi -i "sine=frequency=440:duration=45" \
  -c:v libx264 -preset veryfast -crf 30 -c:a aac -b:a 64k \
  -pix_fmt yuv420p -movflags +faststart "$WORK/sftp-media/test-landscape.mp4"
# 本机 PATH 上没有 ffmpeg：pip install imageio-ffmpeg 后，用下面命令给出的可执行文件路径代替 ffmpeg
# python3 -c 'import imageio_ffmpeg; print(imageio_ffmpeg.get_ffmpeg_exe())'

# 3. 模拟器（共享资源：一台 Android 15 / API 35 的 AVD，headless）
emulator -list-avds
```

## Runbook（每次）

```bash
# 1. 启动模拟器（已运行则跳过；adb devices 里有 emulator-5554 即已运行）
setsid nohup emulator -avd <avd> -no-window -no-audio -no-boot-anim \
  -gpu swiftshader_indirect > "$WORK/emulator.log" 2>&1 < /dev/null &
adb wait-for-device
adb shell getprop sys.boot_completed   # 输出 1 才算启动完成

# 1b. 端口映射（10.0.2.2 不通时必做；映射后应用里主机填 127.0.0.1）
adb -s emulator-5554 reverse tcp:2222 tcp:2222

# 1c. （测 SMB 时）真实 Samba 与端口映射；应用里数据源地址填 127.0.0.1、端口填 1445
scripts/dev/smb-test-server.sh start
adb -s emulator-5554 reverse tcp:1445 tcp:1445

# 2. 启动 SFTP 服务器（setsid 脱离会话；注意：shell 里 & 起的后台进程可能让工具调用等到超时，属预期）
setsid nohup "$WORK/sftp-venv/bin/python" scripts/dev/sftp-server.py \
  > "$WORK/sftp_server.log" 2>&1 < /dev/null &

# 3. 自测 SFTP（列目录 + stat + 读首块；客户端线程非 daemon，务必 finally close，否则挂住）
"$WORK/sftp-venv/bin/python" - <<'EOF'
import paramiko
t = paramiko.Transport(("127.0.0.1", 2222)); t.banner_timeout = 10
try:
    t.connect(username="test", password="test123")
    s = paramiko.SFTPClient.from_transport(t)
    print(s.listdir("/"), s.stat("/test-landscape.mp4").st_size)
    with s.open("/test-landscape.mp4", "rb") as f: print(f.read(16))
finally:
    t.close()
EOF

# 4. 安装被测 APK（基线 tag 用 git worktree 隔离构建，见下节）
adb install -r <apk路径>

# 5. 启动应用
adb shell am start -n cn.vectory.syncplayer/.MainActivity
```

### 应用内配置（一次性，数据随模拟器 AVD 持久）

1. 首启引导弹窗 →「配置数据源」
2. 新建数据源：协议 **SFTP**，主机 `10.0.2.2`（做过 Runbook 1b 的 `adb reverse` 就填 `127.0.0.1`），端口 `2222`，用户 `test`，密码 `test123`
3. TOFU 首连指纹弹窗 → 接受
4. 新建同步关系：数据源 ↔ 本地目录（**本地目录不可嵌套已有同步目录**，否则校验失败）
5. SyncPreview → 下载 tab → 选择 `test-landscape.mp4` → 同步；完成后 Browser 显示条目（如 `0:45 · 640×360 · 416Kbps`）

### 黑盒驱动与日志采集

```bash
ADB=adb
# 读界面（text/content-desc/resource-id/bounds）定位控件中心
$ADB shell uiautomator dump /sdcard/ui.xml && $ADB shell cat /sdcard/ui.xml
$ADB shell input tap X Y          # 点击
$ADB shell input text "..."       # 输入（特殊字符注意转义/分次）
$ADB shell input keyevent 4       # 返回键
$ADB exec-out screencap -p > x.png  # 截图留证（对本应用无效：它设了 FLAG_SECURE，截图是纯黑；界面证据用上面的 uiautomator dump）

# 崩溃采集
$ADB logcat -c                    # 操作前清缓冲
# ...执行操作序列...
$ADB logcat -b crash -d           # crash buffer（空=无 Java 崩溃）
$ADB shell pidof cn.vectory.syncplayer   # 空=进程死亡
$ADB shell getprop ro.build.type  # 模拟器镜像非 user build 可 adb root 取 tombstone：
$ADB root && $ADB shell ls -la /data/tombstones/   # 完事 $ADB unroot
```

### 清理（用毕必做——模拟器是共享资源）

```bash
scripts/dev/smb-test-server.sh stop   # 如果起过 Samba
adb -s emulator-5554 emu kill         # 关模拟器（用过 adb root 的先 adb unroot）
fuser -k 2222/tcp                     # 停 SFTP（勿用 pkill，见坑 1）
```

## 基线版本构建

复现「上一个版本」的行为时用 worktree 隔离，勿切主工作树。只有历史重置（[DECISIONS.md](../DECISIONS.md)
ADR-046）之后打出的 tag 存在于本仓库，重置之前的 tag 已不可用：

```bash
git worktree add "$WORK/sync-vX.Y.Z" vX.Y.Z
cp local.properties "$WORK/sync-vX.Y.Z/"   # scripts/env.sh 要求它存在（sdk.dir 等）
( cd "$WORK/sync-vX.Y.Z" && source scripts/env.sh && ./gradlew assembleDebug )
# APK: app/build/outputs/apk/debug/app-debug.apk（~90MB）
# 冷缓存 + --no-daemon 首次构建可能 >7 分钟：别叠加 -q 与短超时；用毕 git worktree remove --force
```

## 已知坑

1. **`pkill -f sftp-server.py` 自杀**：执行 pkill 的 shell 自身命令行含同样字符串，会匹配到自己。按端口清理：`fuser -k 2222/tcp`。
2. **`./gradlew --stop` 不停 Kotlin 编译守护进程**（kotlin-compiler-embeddable，常驻 ~1GB）。空闲时手动 `kill <pid>`（`ps -eo pid,rss,args | grep KotlinCompileDaemon`）。
3. **paramiko `SFTPServerInterface` 默认方法是 no-op**（返回 `OP_UNSUPPORTED`）——`list_folder/open/stat/lstat` 等必须自己实现对本地 FS 的操作，`scripts/dev/sftp-server.py` 已含完整实现（含路径囚笼：虚拟根 `/` 映射媒体根，拒绝 `../` 逃逸）。
4. **paramiko 客户端线程非 daemon**：自测脚本异常退出前不 `t.close()` 会永久挂住——必须 try/finally。
5. **SFTP 客户端会把 `../` 规范化**：`listdir("../")` 在客户端就被解析，测不出服务端逃逸防护；防护逻辑在服务端 `_jail()`，手工自测覆盖。
6. **`10.0.2.2:<端口>` 的 TCP 连接超时**（2026-12-11 实测）：`ping 10.0.2.2` 通，但 `nc 10.0.2.2 2222` 5 s 无数据，宿主机上的服务收不到连接，应用报「连接超时，请检查网络及服务器状态」。原因没有定位（怀疑模拟器进程继承了宿主机的代理环境变量）。绕过办法是 Runbook 1b 的 `adb reverse` 加 `127.0.0.1`，实测可用。
7. **截图全是黑的**：`MainActivity.kt` 无条件设置 `FLAG_SECURE`（产品的安全特性）。界面证据改用 `uiautomator dump` 的 XML 文本、`dumpsys window`、`logcat`，需要读应用数据时用 `adb root`（userdebug 镜像的 AVD 可用）。
8. **SMB 不要用 impacket 当测试服务端**：`impacket 0.13.1` 的 `smbserver.py` 与应用用的 `jcifs-ng 2.1.10` 不兼容——正确密码在 SESSION_SETUP 返回成功后抛 `SmbException ntStatus=0xc0000001 Signature validation failed`，错误密码时 `jcifs-ng` 解析错误帧越界，会让人误以为应用连不上 SMB。改用真实 Samba：`scripts/dev/smb-test-server.sh start` 用 rootless podman 起一个 `servercontainers/samba`（Samba 4.23.8），只绑定 `127.0.0.1:1445`，账号 `test` / `test123`，共享 `media` 就是 SFTP 的媒体根（只读），所以远端路径只多一层 `/media`（SFTP 的 `/player` 在 SMB 是 `/media/player`）。2026-12-11 用与应用同版本的 `jcifs-ng` 探针对它实测：正确密码 `exists=true`，错密码抛 `SmbAuthException ntStatus=0xc000006d`，共享内不存在的目录 `exists=false`。注意容器端口先于 `smbd` 就绪开始监听，脚本以「容器内能列出共享」为就绪判据，以它的输出为准。
9. **`$WORK` 若在 `/tmp`（tmpfs）**：容量有限且可能被别的进程共用——生成媒体前先算体积；`ffmpeg` 的 `-t` 必须写在输出端，写在输入端会让码率失控、把 `$WORK` 写满。

## 实测记录

- **2026-09-04**：用于复现「按横屏按钮切横屏后退出播放闪退」（v12.3.2 debug APK）。
  注入管线全程走通：数据源/关系配置 → TOFU 接受 → 下载 2.3MB → 播放。
  18+ 操作变体（退出按钮 / 系统返回键 / 横屏后立即退 / 等 4-5s 退 / 唤出控制区后退 / 播放中退 / 连续进出 / 快速方向切换）**均未复现**；无 `FATAL EXCEPTION` / native tombstone / ANR，进程全程存活。
  观察：横屏切换窗口 1080x2400 ↔ 2400x1080 正常；播放器 2-3 秒自动退出（疑似自动化 tap 命中控制区所致，未深究）。
- **2026-12-11**：在一台 Android 15 模拟器上跑「收尾断开」各批与播放器的手工冒烟（SFTP，经 `adb reverse`）；冒烟报告属过程文档，未随仓库发布。SMB 路径当时被第 8 条挡住未能验证；同日换成真实 Samba 后用 `jcifs-ng` 探针验证了服务端可用，应用内的 SMB 路径尚待补验。

## 关联

- `docs/specs/sync.md`：同步引擎、SFTP 协议、错误码
- `docs/specs/storage-security.md`：TOFU、凭证存储（EncryptedSharedPreferences）
- `SMOKE_TESTS.md`：手工冒烟路径；本文件是其中同步类路径在模拟器上的搭建方法

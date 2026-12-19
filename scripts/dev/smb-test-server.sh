#!/usr/bin/env bash
# 真实 Samba 测试服务端：替代与 jcifs-ng 不兼容的 impacket
# （背景见 docs/emulator-media-injection.md 的「已知坑」）。
# - 用 rootless podman 运行 docker.io/servercontainers/samba，只绑定宿主机 127.0.0.1:1445。
# - 账号 test / test123。共享 media = SFTP 测试服务器的同一个媒体根（只读），远端路径与 SFTP 一致。
# - 用法：scripts/dev/smb-test-server.sh start|stop|status|restart|logs
# - 模拟器访问：adb -s emulator-5554 reverse tcp:1445 tcp:1445；
#   应用里服务器地址填 127.0.0.1、端口填 1445（不要用 10.0.2.2，原因见同一节）。
set -u

NAME="${SMB_TEST_NAME:-smb-real}"
IMAGE="${SMB_TEST_IMAGE:-docker.io/servercontainers/samba:latest}"
PORT="${SMB_TEST_PORT:-1445}"
MEDIA="${SMB_TEST_MEDIA:-/tmp/sync-player/sftp-media}"
LOG="${SMB_TEST_LOG:-/tmp/sync-player/smb-test-server.log}"

exists() { podman container inspect "$NAME" >/dev/null 2>&1; }
listening() { ss -ltn 2>/dev/null | grep -q "127.0.0.1:$PORT "; }
# 端口先于 smbd 开始监听，所以以「容器内能列出共享」为就绪判据，不以端口为准。
ready() { podman exec "$NAME" smbclient "//127.0.0.1/media" -U 'test%test123' -c ls >/dev/null 2>&1; }

case "${1:-status}" in
  start)
    if exists; then
      echo "容器 $NAME 已存在"
    else
      mkdir -p "$MEDIA" "$(dirname "$LOG")"
      podman image exists "$IMAGE" 2>/dev/null || podman pull -q "$IMAGE" > "$LOG" 2>&1
      # FAIL_FAST：账号或共享配置写错时容器直接退出，不静默降级。
      podman run -d --name "$NAME" -p "127.0.0.1:$PORT:445" \
        -e ACCOUNT_test=test123 -e NETBIOS_DISABLE=1 -e SAMBA_CONF_LOG_LEVEL=1 -e FAIL_FAST=1 \
        -e "SAMBA_VOLUME_CONFIG_media=[media]; path = /share/media; valid users = test; read only = yes; browseable = yes" \
        -v "$MEDIA:/share/media:Z" "$IMAGE" > "$LOG" 2>&1 \
        || { echo "启动失败，见 $LOG"; exit 1; }
    fi
    ok=0
    for _ in $(seq 1 60); do
      if ready; then ok=1; break; fi
      exists || break
      sleep 1
    done
    if [ "$ok" = 1 ]; then
      echo "Samba 就绪：127.0.0.1:$PORT，账号 test，共享 media（媒体根 $MEDIA，只读）"
    else
      echo "超时：Samba 没有就绪"; tail -n 5 "$LOG"; exit 1
    fi
    ;;
  stop)
    exists && podman rm -f "$NAME" >/dev/null 2>&1
    for _ in $(seq 1 10); do listening || break; sleep 1; done
    if listening; then
      echo "端口 $PORT 仍被占用："; ss -ltnp 2>/dev/null | grep "127.0.0.1:$PORT "
    else
      echo "已停止（镜像保留，下次 start 不用重新拉取）"
    fi
    ;;
  status)
    if exists; then echo "容器 $NAME：存在"; else echo "容器 $NAME：不存在"; fi
    if listening; then echo "127.0.0.1:$PORT：监听中"; else echo "127.0.0.1:$PORT：未监听"; fi
    ;;
  restart)
    "$0" stop >/dev/null; "$0" start
    ;;
  logs)
    podman logs --tail 40 "$NAME" 2>&1
    ;;
  *)
    echo "用法：$0 start|stop|status|restart|logs"; exit 2
    ;;
esac

#!/usr/bin/env bash
source "$(dirname "$0")/common.sh"
exec 9>"$ROOT/run/control.lock"
flock -n 9 || exit 1
if ! starops_running;then echo '当前版本未运行';exit 0;fi
kill -TERM "$pid"
for i in {1..60};do
 if ! starops_running;then rm -f "$PIDFILE";echo 'StarOps 已停止';exit 0;fi
 sleep 1
done
echo '进程尚未退出，请检查日志';exit 1

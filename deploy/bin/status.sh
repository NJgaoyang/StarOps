#!/usr/bin/env bash
source "$(dirname "$0")/common.sh"
if ! starops_running;then echo '当前版本未运行';exit 3;fi
echo "StarOps PID $pid，日志 $LOG"
curl --noproxy '*' -fsS -m 5 "http://$PROBE_ADDRESS:$STAROPS_PORT/health";echo

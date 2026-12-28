#!/usr/bin/env bash
source "$(dirname "$0")/runtime.sh"
starops_check_config
exec 9>"$ROOT/run/control.lock"
flock -n 9 || exit 1
if starops_running;then echo "StarOps 已在运行";exit 1;fi
cd "$ROOT"
echo $$ > "$PIDFILE"
exec "$JAVA" "${jvm[@]}" -jar "$JAR" 9>&- >>"$LOG" 2>&1

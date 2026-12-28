#!/usr/bin/env bash
source "$(dirname "$0")/runtime.sh"
starops_check_config
exec 9>"$ROOT/run/control.lock"
flock -n 9 || exit 1
if starops_running;then echo "StarOps 已运行 PID $pid";exit 0;fi
if (echo >"/dev/tcp/$PROBE_ADDRESS/$STAROPS_PORT") 2>/dev/null;then echo "端口 $STAROPS_PORT 已被占用";exit 1;fi
cd "$ROOT"
nohup "$JAVA" "${jvm[@]}" -jar "$JAR" 9>&- >>"$LOG" 2>&1 </dev/null &
pid=$!
echo "$pid" > "$PIDFILE"
# The first Beijing-time migration can backfill large monitoring tables.
for i in {1..1800};do
 if ! kill -0 "$pid" 2>/dev/null;then echo "启动失败，日志 $LOG";exit 1;fi
 if curl --noproxy '*' -m 2 -fsS "http://$PROBE_ADDRESS:$STAROPS_PORT/health" 2>/dev/null |grep -q '"ready":true';then
  echo "验证命令 $ROOT/bin/doctor.sh 和 curl $PROBE_ADDRESS:$STAROPS_PORT/health"
  address=$STAROPS_ADDRESS
  if [[ "$address" == 0.0.0.0 ]];then
    address=$(hostname -I 2>/dev/null | awk '{print $1}') || address=""
  fi
  echo "StarOps PID $pid 已就绪，访问 ${STAROPS_ORIGIN:-http://${address:-服务器IP}:$STAROPS_PORT}";exit 0
 fi
 sleep 1
done
echo "未就绪，请检查 $LOG";exit 1

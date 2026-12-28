#!/usr/bin/env bash
set -euo pipefail
umask 077
ROOT=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd -P)
source "$ROOT/bin/config.sh"
for dir in logs run audit run/tmp; do
  [[ ! -L "$ROOT/$dir" ]] || { echo "$ROOT/$dir 不支持符号链接"; exit 1; }
  mkdir -p "$ROOT/$dir"
done
PIDFILE=$ROOT/run/starops.pid
LOG=$ROOT/logs/starops.log
JAVA=${STAROPS_JAVA:-"$ROOT/runtime/bin/java"}
JAR=$ROOT/lib/starops.jar
export STAROPS_MODE=LIVE
export SPRING_CONFIG_LOCATION="classpath:/application.yml,optional:file:$ROOT/conf/application.yml"
jvm=("-Djava.io.tmpdir=$ROOT/run/tmp" "-Dstarops.secret-dir=$ROOT/conf" -Xms64m "-Xmx${STAROPS_HEAP:-1024m}" -Dfile.encoding=UTF-8 -Duser.timezone=Asia/Shanghai)
PROBE_ADDRESS=$STAROPS_ADDRESS
if [[ "$PROBE_ADDRESS" == 0.0.0.0 ]];then PROBE_ADDRESS=127.0.0.1;fi
function starops_check_config(){
  if [[ -z ${STAROPS_MYSQL_URL:-} || -z ${STAROPS_MYSQL_USER:-} || -z ${STAROPS_MYSQL_PASSWORD:-} ]];then
    echo "请先在 $CFG 填写 MySQL 元数据库 URL、用户名和密码"; exit 1
  fi
  [[ $STAROPS_PORT =~ ^[1-9][0-9]{0,4}$ && $STAROPS_PORT -le 65535 ]] || { echo '端口无效'; exit 1; }
  echo "配置文件 $CFG"
}
function starops_running(){
 [[ -f "$PIDFILE" ]] || return 1
 read -r pid < "$PIDFILE" || return 1
 [[ "$pid" =~ ^[0-9]+$ && -r /proc/$pid/cmdline ]] && grep -Fzxq -- "$JAR" "/proc/$pid/cmdline"
}

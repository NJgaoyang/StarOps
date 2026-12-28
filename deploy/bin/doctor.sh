#!/usr/bin/env bash
# No service control, schema migrations, or writes to state.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd -P)

mode=${1:-check}
if [[ $mode == uninstall ]];then
 printf '卸载预览（无删除操作）\n程序目录 %s\n服务管理器由安装者注册，先核对 bin/status.sh 和实际服务名\n配置、凭据和运行记录保留在 %s\n管理库及历史数据默认保留，禁止删除业务库\n' "$ROOT" "$ROOT/conf"
 exit 0
fi
[[ "$mode" == check || "$mode" == upgrade ]] || { echo '用法 doctor.sh [check | upgrade 备份.sql | uninstall]';exit 2; }
echo "只读自检 · $ROOT"
df -Ph "$ROOT" | tail -1
source "$ROOT/bin/config.sh"
echo "配置文件 $CFG"
SECRETS=$STAROPS_SECRET_DIR
if find "$SECRETS" -maxdepth 1 \( -type l -o -type f -perm /077 \) -print -quit | grep -q .;then echo '凭据文件存在符号链接或对其他用户可见';exit 2;fi
: "${STAROPS_MYSQL_URL:?缺少管理库配置}" "${STAROPS_MYSQL_USER:?缺少账号}" "${STAROPS_MYSQL_PASSWORD:?缺少管理库密码}"
addr=$STAROPS_ADDRESS;port=$STAROPS_PORT
[[ "$port" =~ ^[1-9][0-9]{0,4}$ && "$port" -le 65535 ]] || { echo "无效端口";exit 2; }
if [[ $addr == 127.0.0.1 ]];then echo "仅本机监听，远程访问需要代理或隧道";fi
if command -v ip >/dev/null && [[ $addr != 0.0.0.0 ]] && ! ip -o -4 addr show | awk '{split($4,a,"/");print a[1]}'|grep -Fxq "$addr";then echo '监听地址未匹配本机 IPv4，请核对网卡和地址';fi
echo "监听 $addr:$port · Secure Cookie $STAROPS_SECURE"
[[ $addr != 0.0.0.0 ]] || addr=127.0.0.1
localurl=http://$addr:$port
origin=${STAROPS_ORIGIN:-$localurl}
if [[ -z ${STAROPS_ORIGIN:-} && ${STAROPS_ADDRESS:-} == 0.0.0.0 ]]; then
  echo "浏览器入口 http://服务器IP:$port，按访问地址校验同源"
else
  echo "浏览器入口 $origin · Host ${origin#*://} · Origin 须与浏览器一致"
fi
if curl -sf --noproxy '*' -m 4 "$localurl/health" |grep -q '"ready":true';then
 echo '本地健康正常'
elif (echo >"/dev/tcp/$addr/$port") 2>/dev/null;then echo '端口已占用，检查启动日志、管理库及是否为本服务'
else echo '端口无响应，若已安装请检查服务进程、绑定地址与防火墙';fi
if [[ $origin == https://* ]];then
 echo 'TLS 终止在上游 HTTPS 代理。检查转发 Host、Cookie、SSE 的 proxy_buffering off 和长连接超时。'
 hp=${origin#*://};domain=${hp%%:*}; tlsport=443; if [[ $hp == *:* ]];then tlsport=${hp##*:};fi
 if command -v openssl >/dev/null;then
  timeout 6 openssl s_client -connect "$domain:$tlsport" -servername "$domain" </dev/null 2>/dev/null | openssl x509 -noout -dates -ext subjectAltName || echo '无法确认入口证书，请核对端口、域名和信任链'
 fi
elif [[ $STAROPS_SECURE == true ]];then echo "HTTP 入口与 Secure Cookie 不匹配，请检查 HTTPS 代理与外部 Origin";fi
if [[ $origin != "$localurl" ]];then curl --noproxy '*' -fsS -m 5 "$origin/health" | grep -q '"ready":true' || echo '入口健康异常，若直连正常请检查代理、证书与 DNS';fi
if [[ $mode == upgrade ]];then
 backup=${2:-}
 [[ -f $backup && -s $backup ]] && grep -q 'CREATE TABLE .*app_user' "$backup" && grep -q 'CREATE TABLE .*op_task' "$backup" && grep -q 'CREATE TABLE .*flyway_schema_history' "$backup" || { echo "需指定含管理库结构和数据的 SQL 备份";exit 3; }
 echo "已识别备份结构，请确认备份时间与恢复演练。升级后核对节点身份、窗口和审批，旧计划重新预检。回退须停平台，恢复匹配旧程序的管理库和配置。"
fi
exec "${STAROPS_JAVA:-$ROOT/runtime/bin/java}" "-Djava.io.tmpdir=$ROOT/run/tmp" -jar "$ROOT/lib/starops.jar" doctor "$mode"

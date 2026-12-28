#!/usr/bin/env bash
source "$(dirname "$0")/common.sh"
secure=true
prepare=false
for arg in "$@";do
 case "$arg" in
  --test) secure=false;;
  --prepare) prepare=true;;
  *) echo '用法 bin/setup.sh [--prepare] [--test]';exit 2;;
 esac
done
[[ ! -e "$CFG" && ! -L "$CFG" ]] || { echo "已有配置 $CFG，请按升级流程处理";exit 1; }
"$ROOT/bin/verify.sh" --files
echo "请使用独立的空 MySQL 管理库。"
read -rp 'MySQL 主机 [127.0.0.1] ' host
read -rp 'MySQL 端口 [3306] ' port
read -rp '库名 [starops] ' schema
read -rp 'MySQL 用户 [starops] ' dbuser
read -rsp 'MySQL 密码 ' dbpass;echo
host=${host:-127.0.0.1};port=${port:-3306};schema=${schema:-starops};dbuser=${dbuser:-starops}
[[ $host =~ ^[A-Za-z0-9.-]+$ && $port =~ ^[1-9][0-9]{0,4}$ && $port -le 65535 && $schema =~ ^[A-Za-z0-9_]+$ && -n "$dbpass" ]] || { echo '请检查管理库连接参数';exit 2; }
read -rp '文件凭据允许访问的 FE 主机（英文逗号分隔，页面账号密码直连可留空） ' hosts
read -rp 'StarOps 本地端口 [8180] ' listen
listen=${listen:-8180}
[[ $listen =~ ^[1-9][0-9]{0,4}$ && $listen -le 65535 ]] || { echo '端口无效';exit 2; }
if [[ -n $hosts ]];then
 [[ $hosts != ,* && $hosts != *, && $hosts != *,,* ]] || { echo '请检查 FE 主机列表';exit 2; }
 IFS=, read -ra entries <<< "$hosts"
 for entry in "${entries[@]}";do
  [[ $entry =~ ^[A-Za-z0-9.-]+(:([1-9][0-9]{0,4}))?$ && ${BASH_REMATCH[2]:-1} -le 65535 ]] || { echo '请检查 FE 主机名或 IPv4 地址';exit 2; }
 done
fi
origin=http://127.0.0.1:$listen
jdbc="jdbc:mysql://$host:$port/$schema?connectionTimeZone=Asia/Shanghai"
if $secure;then
 [[ ${dbuser,,} != root ]] || { echo '生产环境请使用独立的管理库账号';exit 2; }
 if [[ $host != 127.0.0.1 && $host != localhost ]];then jdbc+='&sslMode=VERIFY_IDENTITY';fi
 read -rp '对外 HTTPS 地址（例如 https://ops.example.org） ' origin
 origin=${origin%/}
 [[ $origin =~ ^https://[a-zA-Z0-9.-]+(:[1-9][0-9]{0,4})?$ ]] || { echo '请填写有效的 HTTPS 地址，不包含路径';exit 2; }
 read -rsp '设置 admin 密码（12 至 128 位） ' password;echo
 read -rsp '再次输入 admin 密码 ' repeat;echo
 [[ ${#password} -ge 12 && ${#password} -le 128 && "$password" == "$repeat" && "$password" =~ [^[:space:]] ]] || { echo '两次密码不一致或长度不符合要求';exit 2; }
else
 echo '隔离测试模式，仅限本机 HTTP，启用测试默认密码'
fi
STAROPS_MYSQL_URL="$jdbc" STAROPS_MYSQL_USER="$dbuser" STAROPS_MYSQL_PASSWORD="$dbpass" "$JAVA" "${jvm[@]}" -jar "$JAR" doctor fresh
(
 set -C
 {
  printf 'STAROPS_MYSQL_URL=%q\nSTAROPS_MYSQL_USER=%q\nSTAROPS_MYSQL_PASSWORD=%q\n' "$jdbc" "$dbuser" "$dbpass"
  printf 'STAROPS_HOSTS=%q\nSTAROPS_PORT=%q\nSTAROPS_SECURE=%s\nSTAROPS_ORIGIN=%q\n' "$hosts" "$listen" "$secure" "$origin"
  printf 'STAROPS_ADDRESS=127.0.0.1\nSTAROPS_NOTIFY=false\nSTAROPS_EXECUTION=false\n'
 } > "$CFG"
)
chmod 600 "$CFG"
echo "配置已写入 $CFG"
printf '%s\n' "${password:-}" | "$ROOT/bin/init-admin.sh"
unset dbpass password repeat
if $prepare;then echo '初始化已完成，请由服务管理器启动';else "$ROOT/bin/start.sh";fi

#!/usr/bin/env bash
source "$(dirname "$0")/common.sh"
starops_check_config
[[ $STAROPS_MYSQL_URL =~ ^jdbc:mysql://([A-Za-z0-9.-]+):([0-9]+)/([A-Za-z0-9_]+)(\?.*)?$ ]] || { echo '请用站点工具备份自定义管理库地址';exit 2; }
host=${BASH_REMATCH[1]}
port=${BASH_REMATCH[2]}
db=${BASH_REMATCH[3]}
args=()
if [[ $STAROPS_MYSQL_URL == *sslMode=VERIFY_IDENTITY* ]];then args+=(--ssl-mode=VERIFY_IDENTITY);fi
if [[ -n ${MYSQL_SSL_CA:-} ]];then args+=("--ssl-ca=$MYSQL_SSL_CA");fi
backup=${1:?请指定新的备份目录}
dest=$(realpath -m -- "$backup")
[[ "$dest/" != "$ROOT/conf/"* && "$dest/" != "$ROOT/audit/"* ]] || { echo "备份目录不能在配置或审计目录下";exit 2; }
mkdir -m700 -- "$backup"
MYSQL_PWD="$STAROPS_MYSQL_PASSWORD" mysqldump --no-defaults --protocol=tcp -h "$host" -P "$port" -u "$STAROPS_MYSQL_USER" "${args[@]}" --single-transaction --no-tablespaces --set-gtid-purged=OFF --skip-add-locks --skip-triggers "$db" > "$backup/management.sql"
grep -q 'CREATE TABLE .*app_user' "$backup/management.sql"
tar -C "$ROOT" -czf "$backup/config.tgz" conf
cp "$ROOT/VERSION" "$backup/"
(cd "$backup"; sha256sum management.sql config.tgz VERSION > SHA256SUMS;sha256sum --quiet -c SHA256SUMS)
echo "备份完成，请加密转存 $backup 并验证恢复。"

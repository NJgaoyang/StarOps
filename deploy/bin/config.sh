#!/usr/bin/env bash
# Shared by the service and the read-only diagnostic command.
CFG="$ROOT/conf/starops.env"
if [[ -L "$ROOT/conf" || ! -d "$ROOT/conf" || ! -O "$ROOT/conf" || $(stat -c %a "$ROOT/conf") != 700 ]]; then
  echo "请检查 $ROOT/conf 的属主和权限 700，不支持符号链接"; exit 1
fi
if [[ ! -f "$CFG" || -L "$CFG" || ! -O "$CFG" || $(stat -c %a "$CFG") != 600 ]]; then
  echo "配置文件 $CFG 须由当前用户拥有，权限 600"; exit 1
fi
# Values in this file are literal. Never execute the contents as shell code.
while IFS= read -r line || [[ -n "$line" ]]; do
  line=${line%$'\r'}
  [[ "$line" =~ ^[[:space:]]*(#|$) ]] && continue
  if [[ ! "$line" =~ ^STAROPS_[A-Z0-9_]+= ]]; then
    echo "请检查 $CFG，每行使用 STAROPS_参数名=值"; exit 1
  fi
  export "$line"
done < "$CFG"
unset line
export STAROPS_SECRET_DIR="$ROOT/conf"
export STAROPS_PORT=${STAROPS_PORT:-18180}
export STAROPS_ADDRESS=${STAROPS_ADDRESS:-0.0.0.0}
export STAROPS_SECURE=${STAROPS_SECURE:-false}
# Old packages pinned the connector to UTC. Keep the JDBC calendar aligned with MySQL NOW().
if [[ -n ${STAROPS_MYSQL_URL:-} ]];then
  STAROPS_MYSQL_URL=$(printf '%s\n' "$STAROPS_MYSQL_URL" | sed -E 's#([?&])(connectionTimeZone|serverTimezone)=[^&]*#\1connectionTimeZone=Asia/Shanghai#gI')
  export STAROPS_MYSQL_URL
fi

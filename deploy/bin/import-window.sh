#!/usr/bin/env bash
source "$(dirname "$0")/common.sh"
starops_check_config
[[ $# == 1 && $1 =~ ^window_[a-zA-Z0-9_-]{1,50}$ ]] || { echo '用法 bin/import-window.sh window_审批别名'; exit 1; }
exec "$JAVA" "${jvm[@]}" -jar "$JAR" import-window "$1"

#!/usr/bin/env bash
source "$(dirname "$0")/common.sh"
starops_check_config
exec "$JAVA" "${jvm[@]}" -jar "$JAR" init-admin "${1:-admin}"

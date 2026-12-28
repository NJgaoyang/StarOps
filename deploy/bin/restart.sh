#!/usr/bin/env bash
source "$(dirname "$0")/runtime.sh"
# Validate the database and encryption key while the current instance is still available.
starops_check_config
"$JAVA" "${jvm[@]}" -jar "$JAR" validate
"$ROOT/bin/stop.sh"
exec "$ROOT/bin/start.sh"

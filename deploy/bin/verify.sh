#!/usr/bin/env bash
source "$(dirname "$0")/runtime.sh"
(cd "$ROOT"; sha256sum --quiet -c SHA256SUMS)
echo "发行文件和 Java 版本校验通过"
if [[ ${1:-} != --files ]];then
 starops_check_config
 exec "$JAVA" "${jvm[@]}" -jar "$JAR" validate
fi

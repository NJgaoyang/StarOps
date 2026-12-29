#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
NAME=starops-1.9.33-linux
mkdir -p build
if [[ ${1:-} != --assemble ]];then
 npm --prefix web ci --no-fund --no-audit
 npm --prefix web run api
 npm --prefix web run typecheck
 npm --prefix web run test:unit
 npm --prefix web run build
 "${MVN:-./mvnw}" -B -ntp -Prelease clean verify
fi
cmp docs/starops-v13/database/V1__starops.sql server/src/main/resources/db/migration/V1__starops.sql
cmp docs/starops-v13/database/V2__prototype_gaps.sql server/src/main/resources/db/migration/V2__prototype_gaps.sql
test -s web/dist/index.html
test -s target/starops.jar
unzip -Z1 target/starops.jar >build/archive.lst
if grep -E 'classes/.*/Lab(\$.*)?\.class|reference/|\.env$|fixture' build/archive.lst;then echo '发现非发行内容';exit 1;fi
for file in web/dist/index.html web/dist/assets/*;do
 unzip -p target/starops.jar "BOOT-INF/classes/static/${file#web/dist/}" | cmp - "$file"
done
if [[ ! -x build/runtime/bin/java ]];then
 jlink --add-modules java.se,jdk.crypto.ec,jdk.unsupported,jdk.naming.dns,jdk.charsets,jdk.zipfs,jdk.localedata,jdk.management,jdk.security.auth --include-locales=en,zh --strip-debug --no-header-files --no-man-pages --compress=zip-6 --output build/runtime
fi
stage=$(mktemp -d "$PWD/build/pack.XXXXXXXX")
trap 'rm -rf -- "$stage"' EXIT
root=$stage/$NAME
mkdir -p "$root/lib" "$root/docs"
# Only ship templates. A working installation may contain credentials, logs and mounted data.
mkdir -p "$root/bin" "$root/docs/examples"
install -d -m 700 "$root/conf" "$root/logs" "$root/run" "$root/run/tmp" "$root/audit"
cp -a deploy/guard deploy/starops.service "$root/"
for script in deploy/bin/*.sh;do
  case "$script" in */setup.sh|*/init-admin.sh) continue;;esac
  install -m 755 "$script" "$root/bin/"
done
cp deploy/conf/*.example "$root/docs/examples/"
install -m 600 deploy/conf/starops.env.example "$root/conf/starops.env"
cp -a build/runtime "$root/runtime"
cp target/starops.jar "$root/lib/"
cp -r contracts server/src/main/resources/db/migration "$root/"
cp README.md "$root/"
install -Dm644 docs/images/cluster-overview.png "$root/docs/images/cluster-overview.png"
cp docs/DESIGN-1.9.33.md docs/DEPLOY-1.9.33.md docs/CONFIG-1.9.33.md docs/ACCEPTANCE-1.9.0.md docs/PRODUCTION-1.7.md docs/CHANGES-1.5.md "$root/docs/"
{
 echo 'StarOps 1.9.33 | linux-x86_64 | LIVE'
 build/runtime/bin/java -version 2>&1
 grep 'BOOT-INF/lib/.*jar' build/archive.lst
} >"$root/VERSION"
(cd "$root";find . -type f ! -name SHA256SUMS ! -path './conf/starops.env' -print0 |LC_ALL=C sort -z|xargs -0 sha256sum > SHA256SUMS;bin/verify.sh --files)
tar --owner=0 --group=0 -C "$stage" -czf "$stage/$NAME.tar.gz" "$NAME"
mv "$stage/$NAME.tar.gz" .
sha256sum "$NAME.tar.gz" > "$NAME.tar.gz.sha256"
cat "$NAME.tar.gz.sha256"

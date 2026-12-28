#!/usr/bin/env bash
# Offline package regression. No real credentials, database, or running StarOps needed.
set -euo pipefail
umask 077
archive=$(realpath -e "${1:?请指定安装包}")
base=$(mktemp -d)
trap 'rm -rf -- "$base"' EXIT
cd "$base"
extract_release() {
  mkdir "$1"
  tar -xzf "$archive" --strip-components=1 -C "$1"
  "$1/bin/verify.sh" --files
  test "$(stat -c %a "$1/conf")" = 700
  test "$(stat -c %a "$1/conf/starops.env")" = 600
  test ! -e "$1/conf/.monitor-key"
}
extract_release fresh
test ! -e starops-data
test ! -e fresh/bin/setup.sh
if fresh/bin/start.sh;then exit 1;fi
test ! -e starops-data
echo '通过 空配置和独立安装目录'

mkdir -p old/{bin,conf} starops-data/{logs,secrets,audit,run}
touch old/bin/start.sh
cp fresh/conf/starops.env old/conf/starops.env
value='special!@#$&= space $(touch unwanted)'
printf 'STAROPS_MYSQL_URL=jdbc:mysql://localhost:3306/starops\nSTAROPS_MYSQL_USER=qa\nSTAROPS_MYSQL_PASSWORD=%s\n' "$value" >>old/conf/starops.env
echo 'exit 1' >starops-data/starops.env
head -c 32 /dev/urandom >starops-data/secrets/.monitor-key
echo keep >starops-data/secrets/editor_1_1
echo log >starops-data/logs/starops.log
echo data >starops-data/audit/sentinel
echo '# example' >starops-data/application.yml
echo "$$" >starops-data/run/starops.pid
if fresh/bin/upgrade.sh old;then exit 1;fi
rm starops-data/run/starops.pid
ln -s /dev/null starops-data/secrets/link
if fresh/bin/upgrade.sh old;then exit 1;fi
rm starops-data/secrets/link
fresh/bin/upgrade.sh old
cmp old/conf/starops.env fresh/conf/starops.env
cmp starops-data/secrets/.monitor-key fresh/conf/.monitor-key
cmp starops-data/secrets/editor_1_1 fresh/conf/editor_1_1
cmp starops-data/application.yml fresh/conf/application.yml
cmp starops-data/logs/starops.log fresh/logs/starops.log
test ! -e unwanted
test -s fresh/audit/sentinel
if fresh/bin/upgrade.sh old;then exit 1;fi
echo '通过 旧版字面配置、密钥、日志与防覆盖检查'

extract_release next
touch fresh/run/expired
next/bin/upgrade.sh fresh
diff -r fresh/conf next/conf
diff -r fresh/logs next/logs
test ! -e next/run/expired
test -s next/audit/sentinel
echo '通过 新版整目录升级'

extract_release converted
cp converted/conf/starops.env old/conf/starops.env
mv starops-data custom
printf 'export STAROPS_MYSQL_URL=jdbc:mysql://localhost:3306/starops STAROPS_MYSQL_USER=qa\nSTAROPS_MYSQL_PASSWORD=%q\n' "$value" >custom/starops.env
converted/bin/upgrade.sh old custom
grep -Fqx "STAROPS_MYSQL_PASSWORD=$value" converted/conf/starops.env
test ! -e unwanted
test ! -e starops-data
echo '通过 自定义旧目录、旧配置转义、无外部目录重建'

# Only explicit verification should compare the local scripts with the release manifest.
echo '# local customization' >> converted/bin/common.sh
if converted/bin/verify.sh --files >verify.log 2>&1;then exit 1;fi
grep -Fq './bin/common.sh' verify.log
mv converted/SHA256SUMS saved-manifest
# Stop at Java invocation, without opening a database connection or starting the server.
cat >java-probe <<'PROBE'
#!/usr/bin/env bash
if [[ "$1" == -version ]];then echo 'openjdk version "21.0.1"';exit 0;fi
echo "${!#}" >"$PROBE_OUTPUT"
exit 1
PROBE
chmod 700 java-probe
printf "\nSTAROPS_ADDRESS=127.0.0.1\nSTAROPS_PORT=1\n" >>converted/conf/starops.env
for entry in start foreground restart;do
  export PROBE_OUTPUT="$base/$entry.args"
  if STAROPS_JAVA="$base/java-probe" "converted/bin/$entry.sh" >"$entry.log" 2>&1;then exit 1;fi
  if [[ "$entry" == restart ]];then
    grep -Fxq validate "$PROBE_OUTPUT"
  else
    grep -Fxq "$base/converted/lib/starops.jar" "$PROBE_OUTPUT"
  fi
done
echo '通过 本地修改、手动文件校验和无校验清单启动'

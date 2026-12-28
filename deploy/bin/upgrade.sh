#!/usr/bin/env bash
# Run from a clean release. Never run the old startup scripts during migration.
set -euo pipefail
umask 077
fail() { echo "$*" >&2; exit 1; }
ROOT=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd -P)
(( $# == 1 || $# == 2 )) || fail '用法 bin/upgrade.sh 旧安装目录 [旧版外部数据目录]'
old=$(realpath -e -- "$1")
[[ -f "$old/bin/start.sh" && -d "$old/conf" && ! -L "$old/conf" && -O "$old" ]] || fail '请用原服务账号指定旧安装目录'
legacy=false
state=$old
if [[ ! -f "$old/bin/upgrade.sh" ]];then
  legacy=true
  state=$(realpath -e -- "${2:-$(dirname "$old")/starops-data}") || fail '请指定旧版实际使用的数据目录'
elif (( $# != 1 ));then
  fail '新布局只需指定旧安装目录'
fi
for dir in "$old" "$state";do
  [[ -d "$dir" && -O "$dir" && "$dir/" != "$ROOT/"* && "$ROOT/" != "$dir/"* ]] || fail '请使用相互独立且归当前账号所有的目录'
done
for dir in "$ROOT"/{run,conf,logs,audit} "$state"/{run,logs,audit,secrets};do
  [[ ! -L "$dir" && ( ! -e "$dir" || ( -d "$dir" && -O "$dir" ) ) ]] || fail "目录或属主异常 $dir"
done
exec 9>"$ROOT/run/control.lock"
flock -n 9 || fail '新版正执行其他操作'
if [[ -d "$state/run" ]];then
  exec 8>>"$state/run/control.lock"
  flock -n 8 || fail '旧版正执行其他操作'
fi
for pidfile in "$state/run/starops.pid" "$ROOT/run/starops.pid";do
  if [[ -f "$pidfile" ]];then
    pid=$(cat "$pidfile")
    if [[ "$pid" =~ ^[1-9][0-9]*$ && -d /proc/$pid ]];then fail "请先停止运行中的实例 PID $pid";fi
  fi
done
cmp -s "$ROOT/conf/starops.env" "$ROOT/docs/examples/starops.env.example" &&
  [[ -z $(find "$ROOT/conf" -mindepth 1 ! -name starops.env -print -quit) &&
     -z $(find "$ROOT/logs" "$ROOT/audit" -mindepth 1 -print -quit) ]] || fail '目标已有配置或数据，请使用新解压的安装包'
"$ROOT/bin/verify.sh" --files
work=$(mktemp -d "$ROOT/run/upgrade.XXXXXXXX")
committed=false
cleanup() {
  if ! $committed && [[ -d "$work/template" ]];then
    if [[ -d "$ROOT/conf" ]];then mv -T "$ROOT/conf" "$work/conf";fi
    mv -T "$work/template" "$ROOT/conf"
    if [[ ! -d "$work/logs" ]];then mv -T "$ROOT/logs" "$work/logs"; mkdir "$ROOT/logs";fi
  fi
  rm -rf -- "$work"
}
trap cleanup EXIT
mkdir "$work"/{logs,conf}
if [[ -d "$state/logs" ]];then
  [[ -z $(find "$state/logs" ! -type f ! -type d -print -quit) ]] || fail '旧日志目录含特殊文件，请核对'
  cp -a -- "$state/logs/." "$work/logs/"
fi
cfg=$old/conf/starops.env
if $legacy && [[ -f "$state/starops.env" ]] && ! grep -q '^STAROPS_MYSQL_PASSWORD=.' "$cfg" 2>/dev/null;then
  cfg=$state/starops.env
fi
[[ -f "$cfg" && ! -L "$cfg" && -O "$cfg" && $(stat -c %a "$cfg") == 600 ]] || fail '旧配置须为当前账号所有的普通文件，权限 600'
if $legacy;then
  if [[ "$cfg" == "$state/starops.env" ]];then
    [[ $(stat -c %a "$state") == 700 ]] || fail '旧外置配置目录须为 700'
    # Only the original installer generated shell-escaped files. Import trusted files once.
    env -i PATH="$PATH" HOME="$HOME" bash --noprofile --norc -c '
      set -eu
      source "$1" >/dev/null
      : "${STAROPS_ADDRESS:=127.0.0.1}" "${STAROPS_PORT:=8180}" "${STAROPS_SECURE:=true}"
      for name in "${!STAROPS_@}"; do
        [[ "$name" != STAROPS_HOME ]] || continue
        [[ "${!name}" != *[[:cntrl:]]* ]] || exit 1
        printf "%s=%s\n" "$name" "${!name}"
      done
    ' bash "$cfg" >"$work/conf/starops.env" || fail '旧配置转换失败，请检查旧配置'
  else
    cp -- "$cfg" "$work/conf/starops.env"
  fi
  secretDir=$(sed -n 's/^STAROPS_SECRET_DIR=//p' "$work/conf/starops.env" | tail -1)
  secretDir=${secretDir:-"$state/secrets"}
  [[ "$secretDir" == /* && -d "$secretDir" && ! -L "$secretDir" && -O "$secretDir" && $(stat -c %a "$secretDir") == 700 ]] || fail '请核对旧版凭据目录和权限'
  sed -i '/^STAROPS_\(SECRET_DIR\|HOME\)=/d' "$work/conf/starops.env"
  for yml in "$old/conf/application.yml" "$state/application.yml";do
    [[ -e "$yml" || -L "$yml" ]] || continue
    [[ -f "$yml" && ! -L "$yml" && -O "$yml" ]] || fail '旧 application.yml 异常'
    install -m600 "$yml" "$work/conf/application.yml"
  done
else
  secretDir=$old/conf
fi
[[ -z $(find "$secretDir" -mindepth 1 \( ! -type f -o ! -uid "$UID" \) -print -quit) ]] || fail '配置目录存在非普通文件或属主不符'
if $legacy;then
  for name in starops.env application.yml;do [[ ! -e "$secretDir/$name" ]] || fail "旧凭据与配置重名 $name";done
fi
cp -a -- "$secretDir/." "$work/conf/"
sed -Ei '/^STAROPS_MYSQL_URL=/s#([?&])(connectionTimeZone|serverTimezone)=[^&]*#\1connectionTimeZone=Asia/Shanghai#gI' "$work/conf/starops.env"
chmod 700 "$work"/{logs,conf}
find "$work/conf" -type f -exec chmod 600 {} +
(
  parser=$ROOT/bin/config.sh
  ROOT=$work
  source "$parser"
  [[ -n ${STAROPS_MYSQL_URL:-} && -n ${STAROPS_MYSQL_USER:-} && -n ${STAROPS_MYSQL_PASSWORD:-} ]] || fail '旧库配置不完整'
)
if [[ -d "$state/audit" ]];then
  [[ $(stat -c %d "$state/audit") == "$(stat -c %d "$ROOT")" ]] && ! mountpoint -q "$state/audit" || fail '审计目录请放在同一文件系统，挂载点应位于节点子目录'
fi
mv -T "$ROOT/conf" "$work/template"
mv -T "$work/conf" "$ROOT/conf"
mv -T "$work/logs" "$ROOT/logs"
# Rename only the parent. Never recurse into mounted FE logs.
if [[ -d "$state/audit" ]];then mv -T "$state/audit" "$ROOT/audit";fi
committed=true
echo '已迁移配置、凭据和日志，审计目录随安装目录切换。请核对挂载并执行 bin/verify.sh，再启动服务。'

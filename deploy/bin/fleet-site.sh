#!/usr/bin/env bash
# Create a local Docker target profile. Never pull images or write to a running cluster.
source "$(dirname "$0")/common.sh"
[[ $# == 4 ]] || { echo "用法 fleet-site.sh 目标名 网络前三段 批准单号 有效小时数";exit 2; }
name=$1; net=$2; ticket=$3; hours=$4
[[ $name =~ ^[a-z][a-z0-9-]{1,22}$ && $net =~ ^172\.(1[6-9]|2[0-9]|3[01])\.([0-9]{1,3})$ && ${net##*.} -le 255 && $ticket =~ ^[a-zA-Z0-9_-]{3,60}$ && $hours =~ ^[1-9][0-9]{0,3}$ ]] || { echo '请检查目标名、私网网段、单号和小时数'; exit 2; }
f="$STAROPS_SECRET_DIR/fleet_$name"
[[ ! -e $f && ! -L $f ]] || { echo '文件已存在，未覆盖';exit 2; }
tmp=$(mktemp "$STAROPS_SECRET_DIR/.new.XXXXXX")
trap 'rm -f "$tmp"' EXIT
read -rs -p "请输入已有托管集群的管理密码 " pw
echo
[[ $pw =~ ^[a-f0-9]{32,64}$ ]] || { echo "管理密码格式不符合既有托管环境要求";exit 2; }
cat >"$tmp" <<EOF
kind=DOCKER
network=$net
user=root
password=$pw
versions=3.3.5,3.3.22
actions=UPGRADE,ADD_BE,REMOVE_BE,ADD_OBSERVER,REMOVE_OBSERVER,CREATE_USER,DROP_USER,CREATE_ROLE,DROP_ROLE,GRANT,REVOKE,ASSIGN,UNASSIGN
database=workspace
prefix=demo_
privileges=SELECT,INSERT,UPDATE,DELETE
maxBE=4
minBE=1
maxObserver=2
expires=$(($(date +%s)+hours*3600))
ticket=$ticket
EOF
for r in fe be;do for v in 3.3.5 3.3.22;do
 id=$(/usr/bin/docker image inspect "starrocks/$r-ubuntu:$v" --format '{{.Id}}')
 [[ $id =~ ^sha256:[a-f0-9]{64}$ ]]
 echo "$r.$v=$id" >>"$tmp"
done;done
ln "$tmp" "$f"
echo "已生成 $f。核对镜像与范围后，将 $net.10 追加到 STAROPS_HOSTS，将 $name 追加到 STAROPS_CHANGE_SITES，重启平台生效。"

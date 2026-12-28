# 站点控制组件

只有审批后的 Linux 安装式 3.3.22 节点可选用。应用不会自动安装或激活。本组件尚未在现场进行真实启停验证，须先对目标脚本、部署目录、身份、数据卷、PID 机制和独立证明来源作现场复核。没有证明生产者时不能启用。

- 审批方将 starops-guard 放在 /usr/local/libexec，使用系统 Python 3，作为独立、非 root、仅限固定命令的 SSH 账号入口。原始命令和强制命令均为 `/usr/local/libexec/starops-guard --stdio-v1`。该账号必须匹配目标服务 UID，和只读 SSH 账号分开。禁用交互会话、端口转发和其他命令。每个实例有独立状态目录 /var/lib/starops-guard，归服务 UID 持有，权限 700，不共用状态。执行前检查审批文件、探针文件、脚本及父级路径均为 root 持有，不可由组或其他用户写入，不经过符号链接。
- 管理机 conf/control_集群ID_节点ID 需要 authorized、service、build、engineId、host、address、fingerprint、user、privateKeyBase64、startSha256、stopSha256。authorized 必须为 true，service 为 INSTALL_GUARD_V1。address 含端口。管理机 evidence_集群ID 的 evidence 值为单行 JSON，包含 cluster、按计划排序的 nodes 字符串 ID 数组、actions、approvalId、topologyRevision、drainRevision、observedMs、expiresMs。证据最多 30 秒有效，每步复核。
- 管理机证明必须由独立来源逐一确认 mounts、identity、noAutoRestart、remoteFencing、scriptVerified、metadataCurrent、completeReplicaMap、trafficControl、capacity、backup、independentManagement、healthyVoters、journal、offlineInventory 和 topologyPolicyPassed。replicaMap.tablets 每项提供 replicas、mode 和 members，成员是节点 ID 字符串。完整清单由站点核验，平台按目标去除不可用成员并计算法定数。不要把这些字段写成固定常量。
- 节点 /etc/starops/guard.json 为 JSON 对象，包含 enabled、uid、cluster、node、dataDir、device、inode、executable、startSha256、stopSha256。node 对象与请求中的 id、kind、role、engineVersion、engineId、host、servicePort 及类型一致。设备号和 inode 必须对应原有非空数据目录。停止前读取 /opt/starrocks 下 fe/bin/fe.pid 或 be/bin/be.pid 并核对 /proc 身份。仅支持固定安装布局，FE 与 BE 启动脚本仅传 --daemon，BE 停止仅传 -g，FE 停止不传参数。
- 独立流量控制器和探针需原子更新 /run/starops/evidence.json。每条记录匹配请求的 cluster、task、phase、epoch、node、seq、planHash、approval，并具有 observedMs、expiresMs、identityMatches、fenced、mounts、approved、topologyPolicyPassed。approval 绑定 approvalId、topologyRevision、digest 和 drain。探针结果必须新于派发并在 5 秒内，阶段全部条件见同目录程序的 FLAGS。停止前还核对 pid、startTicks、pidVerified、全部排空条件及本机 30 秒内同一计划的排空回执。若现场无法形成这些独立证明，保持只读。
- 请求与回执按单行 JSON 传输。程序使用排他文件锁和持久回执，拒绝旧代次和重复派发。只读对账必须匹配此前的 dispatchKey、节点、任务和代次，再检查当下的独立事实。保留状态目录及变更记录，未知结果不得自动重发。部署方还需保证系统时间同步、独立的 SSH 信任链及探针数据来源。

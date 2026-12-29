## StarOps 1.9.32 · FE 审计日志断点恢复与采集告警

修复 FE 审计日志单行超过 2 MiB 后，采集器反复读取同一位置、后续 SQL 无法入库的问题。

[Linux x86_64 安装包](https://github.com/NJgaoyang/StarOps/releases/download/v1.9.32/starops-1.9.32-linux.tar.gz) · [SHA-256 校验文件](https://github.com/NJgaoyang/StarOps/releases/download/v1.9.32/starops-1.9.32-linux.tar.gz.sha256) · [升级手册](https://github.com/NJgaoyang/StarOps/blob/v1.9.32/docs/DEPLOY-1.9.32.md#5-升级已有实例)

### 审计采集

- SSH 和本地挂载均支持分段读取。单行不超过 8 MiB 时，读取完整记录后解析。
- 超过 8 MiB 时，仅跳过该条记录，登记 `AUDIT_LINE_LONG`，继续采集下一条 SQL。跳过进度可跨轮次、跨重启保存，原始 FE 日志不受影响。
- 采集恢复后自动关闭中断记录，保留历史缺口。趋势图可显示超长日志导致的中断原因。

### 钉钉通知

同一集群、采集器和目标连续失败 3 次后，触发一条严重通知。持续失败期间同一中断只通知一次，恢复时可发送一条恢复通知。单条超限日志被跳过不会触发持续失败告警。

请确认 `conf/starops.env` 中已开启 `STAROPS_NOTIFY=true`，并在钉钉机器人中订阅「节点状态」和「严重」。如需恢复消息，请同时勾选「恢复」。通知遵循维护期静默设置。可在「最近通知」查看投递结果。

### 从 1.9.31 升级

备份管理库与配置，保留 FE 当前日志及未压缩的轮转文件。将安装包解压到独立目录，按升级手册执行 `bin/upgrade.sh`。沿用原管理库和日志来源，启动后自动从已保存的偏移量续读，无需手工改库或重启 StarRocks。已删除或压缩的日志可能无法补读。

安装包内含 Java 21 运行时。下载后执行以下命令校验。

```bash
sha256sum -c starops-1.9.32-linux.tar.gz.sha256
```

SHA-256 `7a3c0e2094a0a05f60a20c6a327304d0d1b90f07b5b6774912aeb2d659addc32`

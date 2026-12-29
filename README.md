# StarOps · StarRocks 集群运维平台

StarOps 是面向 DBA、运维和数据开发人员的中文 Web 控制台。你可以在同一处接入多个 StarRocks 集群，查看查询延迟与资源趋势，定位慢 SQL，管理各 FE 上的会话，并追踪告警和运维操作。

[下载 1.9.32 安装包](https://github.com/NJgaoyang/StarOps/releases/download/v1.9.32/starops-1.9.32-linux.tar.gz) · [版本更新](https://github.com/NJgaoyang/StarOps/releases/tag/v1.9.32) · [快速部署](#快速部署) · [接入集群](#接入集群) · [升级与备份](#升级与备份)

![StarOps 集群总览，展示业务 QPS、查询延迟 P95、连接数、FE 和 BE 在线情况、主机资源与活动告警](docs/images/cluster-overview.png)

*StarOps 1.9.31 集群总览实机截图，集群名称和主机地址已替换为示例值。*

## 1.9.32 更新

修复 FE 审计日志超长单行阻塞。保留原管理库与日志来源后自动续读，单条超过 8 MiB 的日志会登记缺口并跳过。同一目标的采集器连续失败 3 次时，通过钉钉「节点状态」发送严重通知。详见[采集配置](docs/CONFIG-1.9.32.md#采集持续失败通知)。

## 主要功能

| 模块 | 可以做什么 |
| --- | --- |
| 集群监控 | 查看 FE、BE 在线情况和 Leader，分析业务 QPS、P95 延迟、连接数、CPU、内存和磁盘趋势，组合自定义看板。 |
| 查询与负载 | 按 FE 筛选会话，停止查询或断开连接。结合 SQL 审计排查慢查询、数据变更、资源组和物化视图任务。 |
| 数据开发 | 浏览库表和字段注释，使用 SQL 补全和查询历史。编辑器仅允许 SELECT，优先执行选区，否则执行光标所在语句。 |
| 集群运维 | 查看日志、参数和巡检结果，跟踪运维任务。配置执行环境并授权后，可进行引擎升级、扩缩容和数据库授权。 |
| 监控告警 | 根据节点状态和资源阈值触发告警，配置钉钉机器人，查看恢复事件及通知记录。 |
| 系统管理 | 统一管理集群接入、采集来源、用户权限、操作审计、数据保留和元数据库容量。 |

## 快速部署

适用于 **Linux x86_64** 单机部署。准备一个独立的 **MySQL 8** 元数据库，服务器需有 Bash、curl、flock、tar 和 GNU coreutils。安装包自带 Java 21 和前端静态资源，支持直接通过 HTTP 访问。

已有实例请跳到[升级与备份](#升级与备份)，保留原元数据库、配置和密钥。

### 1. 准备元数据库

MySQL 用于保存平台账号、集群配置、告警和采集历史。已有专用空库时可跳过建库。

```sql
CREATE DATABASE starops CHARACTER SET utf8mb4;
```

为专用账号授予该库的 `SELECT`、`INSERT`、`UPDATE`、`DELETE`、`CREATE`、`ALTER`、`INDEX`、`DROP` 和 `REFERENCES` 权限。平台首次启动时自动建表，StarRocks 连接信息在登录后填写。

### 2. 下载安装包

用运行 StarOps 的账号进入可写的安装目录，下载 [Linux 安装包](https://github.com/NJgaoyang/StarOps/releases/download/v1.9.32/starops-1.9.32-linux.tar.gz) 和 [SHA-256 校验文件](https://github.com/NJgaoyang/StarOps/releases/download/v1.9.32/starops-1.9.32-linux.tar.gz.sha256)。离线部署可将这两个文件复制到目标服务器后从校验步骤开始。

```bash
set -e
base=https://github.com/NJgaoyang/StarOps/releases/download/v1.9.32
pkg=starops-1.9.32-linux.tar.gz
curl -fLO "$base/$pkg"
curl -fLO "$base/$pkg.sha256"
sha256sum -c "$pkg.sha256"
test ! -e starops-1.9.32-linux
tar -xzf "$pkg"
cd starops-1.9.32-linux
```

### 3. 配置并启动

编辑 `conf/starops.env`，按实际环境修改前三项。等号后直接填值，不加引号。

```ini
STAROPS_MYSQL_URL=jdbc:mysql://127.0.0.1:3306/starops?connectionTimeZone=Asia/Shanghai
STAROPS_MYSQL_USER=starops
STAROPS_MYSQL_PASSWORD=替换为实际密码
```

```bash
chmod 600 conf/starops.env
./bin/start.sh
./bin/status.sh
./bin/doctor.sh
```

打开 `http://服务器IP:18180`。全新安装的管理员账号为 `admin`，初始密码为 `123456`，首次登录无需强制改密。请将访问限制在可信管理网内，并及时修改默认密码。

<details>
<summary>自定义端口与 Nginx 反向代理</summary>

修改 `conf/starops.env` 中的 `STAROPS_PORT` 即可更换监听端口。直接通过 HTTP 访问时保留 `STAROPS_SECURE=false`，`STAROPS_ORIGIN` 留空。修改后执行 `./bin/restart.sh`。

如果由同机 Nginx 提供独立 HTTPS 域名，可参考安装包的 `docs/examples/nginx.conf.example`。例如访问地址为 `https://ops.example.org` 时，使用以下配置并确保代理转发至相同的后端端口。

```ini
STAROPS_ADDRESS=127.0.0.1
STAROPS_PORT=18180
STAROPS_SECURE=true
STAROPS_ORIGIN=https://ops.example.org
```

`STAROPS_ORIGIN` 只填写浏览器地址的协议、域名和非默认端口，不包含路径或末尾斜杠。示例配置适用于域名根路径。部署到已有的 `/starops/` 子路径时，还需保留静态资源、API 和 Cookie 路径的代理规则。

</details>

## 接入集群

在 **系统管理 → 集群管理 → 接入集群** 填写 FE 查询地址（例如 `fe.example.org:9030`）、StarRocks 账号和密码，确认接入后打开集群总览。可使用单个 Nginx TCP 代理地址，平台通过 `SHOW FRONTENDS` 发现实际节点。

| 需要查看的内容 | 接入条件 |
| --- | --- |
| 节点和性能指标 | 平台能访问各 FE、BE 上报的 HTTP 指标端口。如使用容器映射，可在采集配置中修改指标地址。 |
| 所有 FE 的会话 | 平台能访问各 FE 的查询端口，账号具备相应权限。三台均读取成功时显示 `3 / 3 FE`。仅代理可达时，多 FE 集群只能展示入口快照。 |
| 主机 CPU 和内存 | 在采集配置中设置主机 SSH 并核对指纹，无需安装额外采集组件。 |
| SQL 分析、慢 SQL 和业务 QPS | 接入已有审计表，或通过 SSH 读取各 FE 的 `fe.audit.log`。业务 QPS 排除已识别的平台采集语句。 |
| 钉钉通知 | 设置 `STAROPS_NOTIFY=true` 并重启，在「监控告警 → 钉钉机器人」配置 Webhook 和通知范围。 |

## 升级与备份

以 1.9.31 升级到 1.9.32 为例。使用原服务账号，确保新旧目录在同一文件系统，并已安装 MySQL 8 客户端。先按[第 2 步](#2-下载安装包)在旧目录旁解压新版本，然后返回上级目录（`cd ..`），**不要覆盖旧目录，也不要提前编辑或启动新版**。

暂停新任务，确认在途操作已结束。以下命令在新旧目录的共同父目录执行。

```bash
set -e
old="$PWD/starops-1.9.31-linux"
new="$PWD/starops-1.9.32-linux"
backup="$PWD/backup-before-1.9.32-$(date +%Y%m%d-%H%M%S)"
"$old/bin/stop.sh"
"$old/bin/backup.sh" "$backup"
(cd "$backup" && sha256sum -c SHA256SUMS)
cd "$new"
./bin/upgrade.sh "$old"
./bin/doctor.sh upgrade "$backup/management.sql"
./bin/verify.sh
```

升级会沿用原配置、密钥、监听端口和元数据库。请核对审计目录及挂载路径，确认备份可恢复，再执行 `./bin/start.sh` 和 `./bin/status.sh`。由 systemd 托管时，使用服务管理命令启停，并更新服务路径。新旧实例不能同时使用同一元数据库。

早期外部数据目录迁移、北京时间迁移及回退步骤见[部署与升级手册](docs/DEPLOY-1.9.32.md#5-升级已有实例)。

## 从源码构建

准备 Linux x86_64、JDK 21、Node.js 22.12+、npm 和 unzip。在仓库根目录执行 `./package.sh`。脚本使用 Maven Wrapper，自动生成接口类型、执行测试、构建前后端并生成 Linux 安装包和校验文件。

[部署与运维手册](docs/DEPLOY-1.9.32.md) · [配置说明](docs/CONFIG-1.9.32.md) · [OpenAPI 接口定义](contracts/openapi.json)

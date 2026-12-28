import { beijingIso, displayTime } from "./time.mjs";
import { ref, shallowRef } from "vue";
import { ElMessage, ElMessageBox } from "element-plus";
import type { components } from "./contracts";
type Session = components["schemas"]["Session"];
export const session = shallowRef<Session>();
export const cid = ref(""),
  admin = () => session.value?.user.role === "ADMIN";
export function can(k: string) {
  return (
    admin() ||
    session.value?.grants
      .find((g) => g.clusterId === cid.value)
      ?.actions.includes(k)
  );
}
export const lastFailure = ref<any>();
let csrf = "",
  ctrl = new AbortController();
export function clear() {
  ctrl.abort();
  ctrl = new AbortController();
}
export const root = () => "/clusters/" + cid.value;
export function clean(o: any) {
  return Object.fromEntries(
    Object.entries(o).filter(
      ([k, v]) => v !== undefined && v !== "" && v !== null,
    ),
  );
}
export function query(o: any) {
  return "?" + new URLSearchParams(clean(o) as any);
}
export async function api(
  path: string,
  body?: any,
  method = body ? "POST" : "GET",
  quiet = false,
): Promise<any> {
  const cancellation = ctrl.signal;
  try {
    let res = await fetch(
      "/api/v1" + (path.startsWith("/") ? path : root() + "/" + path),
      {
        signal: cancellation,
        method,
        headers: {
          "Content-Type": "application/json",
          "X-CSRF-Token": csrf,
          "Idempotency-Key": Array.from(
            crypto.getRandomValues(new Uint8Array(18)),
            (x) => x.toString(16).padStart(2, "0"),
          ).join(""),
        },
        body: body ? JSON.stringify(body) : undefined,
      },
    );
    if (res.headers.get("content-type")?.includes("text/csv")) {
      const blob = await res.blob(),
        link = document.createElement("a");
      cancellation.throwIfAborted();
      link.href = URL.createObjectURL(blob);
      link.download =
        "StarOps-" + (body?.domain || "logs") + "-" + Date.now() + ".csv";
      link.click();
      setTimeout(() => URL.revokeObjectURL(link.href), 1000);
      return;
    }
    let r = await res.json();
    cancellation.throwIfAborted();
    if (!res.ok) {
      if (res.status === 401 && session.value) {
        clear();
        session.value = undefined;
        location.hash = "/login";
      }
      lastFailure.value = {
        requestId: r.requestId,
        status: res.status,
        code: r.code,
        time: beijingIso(Date.now()),
      };
      throw Error(
        (r.message || "请求未完成") + (r.requestId ? " · " + r.requestId : ""),
      );
    }
    if (r.csrfToken) csrf = r.csrfToken;
    return r;
  } catch (e: any) {
    if (e.name !== "AbortError" && !quiet)
      ElMessage({
        type: "error",
        message: e.message,
        grouping: true,
        showClose: true,
        duration: 6000,
      });
    throw e;
  }
}
export async function confirm(
  text: string,
  title = "确认操作",
  action = "确认",
) {
  return ElMessageBox.confirm(text, title, {
    confirmButtonText: action,
    cancelButtonText: "取消",
    type: "warning",
  }).then(
    () => true,
    () => false,
  );
}
export async function requestText(
  title: string,
  message: string,
  validate: (value: string) => boolean,
  error: string,
) {
  return ElMessageBox.prompt(message, title, {
    confirmButtonText: "确认",
    cancelButtonText: "取消",
    inputPlaceholder: message,
    inputValidator: (value) => validate((value || "").trim()) || error,
    closeOnClickModal: false,
  }).then(
    ({ value }) => value.trim(),
    () => undefined,
  );
}
export const ok = (message = "已保存") =>
  ElMessage({ type: "success", message, grouping: true });
export const num = (v: any, max = 2) =>
  v == null
    ? "—"
    : Number(v).toLocaleString("zh-CN", { maximumFractionDigits: max });
export const bytes = (v: any) =>
  v == null
    ? "—"
    : v >= 1e12
      ? num(v / 1e12) + " TB"
      : v >= 1e9
        ? num(v / 1e9) + " GB"
        : v >= 1e6
          ? num(v / 1e6) + " MB"
          : num(v) + " B";
export const date = displayTime;
export const states: Record<string, string> = {
  postDeskStopQuery: "停止查询",
  postDeskDisconnect: "断开连接",
  getDeskSessions: "查看当前会话",
  NODE: "节点状态",
  RESOURCE: "资源使用",
  SLOW_SQL: "慢查询",
  LOAD: "数据导入",
  MV: "物化视图",
  OP_RESULT: "运维结果",
  RECOVERY: "恢复",
  SIGNED: "加签验证",
  KEYWORD: "关键词验证",
  ENTERPRISE: "企业机器人",
  SENDING: "发送中",
  DEAD: "发送失败",
  TEST: "测试环境",
  PROD: "生产环境",
  DEV: "开发环境",
  DOCKER: "容器部署",
  LINUX: "主机部署",
  K8S: "容器编排",
  DIRECT: "直接采集",
  KEY: "密钥",
  PASSWORD: "密码",
  FE: "前端节点",
  BE: "后端节点",
  INFO: "信息",
  WARN: "警告",
  ERROR: "错误",
  LEADER: "主节点",
  BACKEND: "后端节点",
  OBSERVER: "观察节点",
  FOLLOWER: "从节点",
  MONITOR: "监控采集",
  DING: "钉钉通知",
  SSH: "远程运维",
  AUDIT: "审计日志",
  BUSINESS: "业务 SQL",
  DML: "数据变更",
  PROBE: "疑似探活",
  COLLECTOR: "采集 SQL",
  INFERRED: "采集 SQL（推断）",
  PROC: "实时查询",
  DETAIL: "查询详情",
  SELECT: "查询",
  INSERT: "插入",
  UPDATE: "更新",
  DELETE: "删除",
  CLUSTER: "集群",
  LIVE: "真实环境",
  MOCK: "模拟环境",
  DRAFT: "草稿",
  REVIEW: "待核对",
  BLOCKED: "已拦截",
  ADD_BE: "扩容后端节点",
  REMOVE_BE: "缩容后端节点",
  ADD_OBSERVER: "扩容观察节点",
  REMOVE_OBSERVER: "缩容观察节点",
  CREATE_USER: "创建用户",
  DROP_USER: "删除用户",
  CREATE_ROLE: "创建角色",
  DROP_ROLE: "删除角色",
  ASSIGN: "分配角色",
  UNASSIGN: "取消角色",
  GRANT: "授予权限",
  REVOKE: "撤销权限",
  INSTALL: "历史部署",
  UPGRADE: "引擎升级",
  ONLINE: "在线",
  CONNECTING: "正在采集",
  OFFLINE: "离线",
  PENDING_APPROVAL: "待连接",
  PENDING_MONITOR: "待连接",
  NOT_CONFIGURED: "未配置",
  COLLECT_FAILED: "采集失败",
  OPTIONAL: "无需配置",
  WRONG_METRICS: "节点指标类型不符",
  PARTIAL: "部分可用",
  UNKNOWN: "未知",
  OPEN: "待确认",
  ACKED: "处理中",
  CLOSED: "已关闭",
  PASS: "通过",
  BLOCK: "已拦截",
  SUCCESS: "成功",
  SUCCEEDED: "成功",
  FINISHED: "已完成",
  FAILED: "失败",
  RUNNING: "运行中",
  CANCELLED: "已取消",
  TIMEOUT: "超时",
  LOST_PENDING: "待回补",
  UNSUPPORTED: "未接入",
  SUPPORTED: "可用",
  GAP: "断采",
  HttpTimeoutException: "指标端点访问超时",
  HttpConnectTimeoutException: "指标端点连接超时",
  ConnectException: "连接失败",
  NO_AUDIT_TABLE: "未接入 SQL 审计源",
  MISSING_AUDIT_FILE: "未找到 FE 审计日志",
  NO_HOST_MAPPING: "未配置物理主机采集源",
  NO_DISTRIBUTION: "未配置全 FE 耗时分布表",
  NO_SAMPLE: "暂无采样",
  NO_APPROVED_ENDPOINT: "节点离线或未配置指标地址",
  metrics: "节点指标",
  host_metrics: "主机指标",
  jdbc: "数据库连接",
  attempts: "写入请求",
  audit: "SQL 审计",
  latency_distribution: "集群耗时分布",
  loads: "导入任务",
  stream: "流式导入",
  mv: "物化视图",
  replica_status: "副本抽查",
  topology: "集群拓扑",
  storage: "存储容量",
  current_queries: "运行中查询",
  query_detail: "查询明细",
  profile: "执行计划",
  connection_total: "总连接数",
  alert_state: "节点告警",
  audit_file: "审计日志",
  cluster: "集群",
  NO_BINDING: "未配置监控账号",
  NO_TOPOLOGY: "节点列表不可用",
  NO_EVIDENCE: "未取得有效样本",
  NO_QUERY_DETAIL: "FE 暂无查询明细",
  NO_COLLECT_AUTH: "未授权读取查询明细",
  NO_GLOBAL_TOTAL: "无有效连接数",
  NO_APPROVED_TABLE: "未指定副本表",
  NO_REPLICA_TABLE: "未发现可用本地表",
  NO_REPLICA_ROWS: "未返回副本记录",
  NO_ATTEMPT_TABLE: "未找到写入请求表",
  INVALID_COLUMNS: "数据源字段不匹配",
  SQL_PROBE_FAILED: "数据库查询失败",
  HOST_PARTIAL: "部分主机未配置",
  SSH_LOGIN: "SSH 登录失败",
  SSH_HOST_KEY: "SSH 指纹不一致",
  SSH_READ: "主机指标读取失败",
  SSH_CONNECT: "SSH 连接失败",
  UNREACHABLE: "无法连接数据库",
  LOCAL: "本机",
  SocketTimeoutException: "读取超时",
  UnknownHostException: "主机名解析失败",
  IOException: "读取失败",
  SQLException: "数据库查询失败",
  DENIED: "权限不足",
  RECOVERED: "已恢复",
  OK: "正常",
  STALE: "已过期",
  SKIPPED: "已跳过",
  PAUSED: "已暂停",
  NEEDS_REVIEW: "待对账",
  VERIFIED: "已核验",
  PLANNED: "待执行",
  QUEUED: "排队中",
  ADMIN: "管理员",
  USER: "普通用户",
  ATTENTION: "需关注",
  PENDING: "待审批",
  APPROVED: "已审批",
  ENABLED: "已启用",
  DISABLED: "已停用",
  WARNING: "警告",
  CRITICAL: "严重",
  SENT: "已发送",
  START: "启动",
  STOP: "停止",
  RESTART: "重启",
  ROLLING_RESTART: "滚动重启",
  PAUSE: "暂停",
  RESUME: "恢复",
  RETRY: "重试",
  CANCEL_REMAINING: "取消剩余",
  RECONCILE: "对账",
  DRAIN: "排空",
  VERIFY: "健康核验",
  REFRESH_MV: "刷新物化视图",
  RETRY_LOAD: "重试导入",
  ACK: "确认",
  CLOSE: "关闭",
  REOPEN: "重开",
};
export const label = (v: any) => states[v] ?? v ?? "—";
export function tone(v: any) {
  return /^(ENABLED|ONLINE|SUCCESS|SUCCEEDED|SUPPORTED|PASS|OK|VERIFIED|APPROVED|FINISHED|SENT)$/.test(
    v,
  )
    ? "green"
    : /^(OFFLINE|BLOCK|FAILED|COLLECT_FAILED|CRITICAL|OPEN|NEEDS_REVIEW|ERROR)$/.test(
          v,
        )
      ? "red"
      : /^(WARNING|ACKED|PENDING|PENDING_APPROVAL|PENDING_MONITOR|PARTIAL|ATTENTION|PAUSED)$/.test(
            v,
          )
        ? "orange"
        : "gray";
}
export const keys = [
  "read_qps",
  "read_Bps",
  "stream_load_handled_qps",
  "stream_load_received_Bps",
  "connections",
  "latency_p95_ms",
  "cpu_pct",
  "mem_pct",
];
export const colors = [
  "#266ac1",
  "#168477",
  "#6277a3",
  "#bc7926",
  "#116d8b",
  "#b3261e",
  "#4558a1",
  "#47742b",
];
export function display(k: string, v: any) {
  if (k === "endpoint" && v === "LOCAL") return "本机";
  if (k === "warnings" && Array.isArray(v)) {
    const names: Record<string, string> = {
      cpuPct: "CPU",
      memPct: "内存",
      diskPct: "磁盘",
    };
    return v.map((key) => names[key] ?? label(key)).join("、") || "—";
  }
  if (k === "kind" && (v === "FE" || v === "BE")) return v;
  if (v == null) return "—";
  if (k.endsWith("Port")) return String(v);
  if (typeof v === "boolean") return v ? "是" : "否";
  if (
    k.endsWith("At") ||
    ["at", "time", "lastHeartbeat", "lastSeen"].includes(k)
  )
    return date(v);
  if (k.endsWith("Bytes")) return bytes(v);
  if (k.endsWith("Pct")) return num(v) + "%";
  if (k.endsWith("Ms")) return num(v) + " ms";
  if (
    [
      "name",
      "object",
      "database",
      "account",
      "host",
      "maskedSql",
      "username",
      "queryId",
      "table",
      "summary",
      "message",
      "note",
    ].includes(k)
  )
    return String(v);
  if (Array.isArray(v)) return v.map(label).join("、") || "—";
  if (typeof v === "number") return num(v);
  if (
    (k === "reason" || k === "reasonCode") &&
    label(v) === v &&
    /^[a-zA-Z_]+$/.test(String(v))
  )
    return "采集异常，请检查网络、权限和数据来源";
  return label(v);
}
export async function copy(value: string) {
  if (navigator.clipboard) await navigator.clipboard.writeText(value);
  else {
    const t = document.createElement("textarea");
    t.value = value;
    document.body.append(t);
    t.select();
    document.execCommand("copy");
    t.remove();
  }
  ok("已复制");
}

export function deliveryRow(row: any) {
  return {
    ...row,
    reason:
      row.reason === "平台外发开关已关闭" ? "投递时平台外发未开启" : row.reason,
    state:
      ({ PENDING: "待发送", RETRY: "等待重试", UNKNOWN: "结果未核实" } as any)[
        row.state
      ] || row.state,
  };
}

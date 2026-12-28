import { session, cid } from "./api";
export function personal(key: string) {
  return "starops." + session.value?.user.id + "." + cid.value + "." + key;
}
export function stored(k: string, fallback: any) {
  try {
    return JSON.parse(localStorage.getItem(personal(k)) || "null") ?? fallback;
  } catch {
    return fallback;
  }
}
export function save(k: string, value: any) {
  localStorage.setItem(personal(k), JSON.stringify(value));
}
export function download(name: string, obj: any, csv = false) {
  const a = document.createElement("a");
  a.download = "StarOps-" + name + "-" + Date.now() + (csv ? ".csv" : ".json");
  a.href = URL.createObjectURL(
    new Blob([csv ? "\ufeff" + obj : JSON.stringify(obj, null, 2)], {
      type: csv ? "text/csv" : "application/json",
    }),
  );
  a.click();
  setTimeout(() => URL.revokeObjectURL(a.href), 1000);
}
export function asCSV(rows: string[][]) {
  return rows
    .map((row) =>
      row
        .map(
          (value) =>
            '"' +
            (/^\s*[=+\-@\t\r]/.test(value) ? "'" : "") +
            value.replaceAll('"', '""') +
            '"',
        )
        .join(","),
    )
    .join("\r\n");
}
const remedies: Record<string, string> = {
  NO_ATTEMPT_TABLE: "在采集配置中指定写入请求表",
  NO_DISTRIBUTION: "可接入 SQL 审计或完整分布表",
  NO_GLOBAL_TOTAL: "暂无有效连接数，可从会话管理查看当前连接",
  NO_APPROVED_ENDPOINT: "核对节点在线状态、受信指标端点及白名单",
  NO_AUDIT_TABLE: "请接入审计表或日志，以免遗漏短查询",
  NO_EVIDENCE: "未取得可用样本，核对版本、字段和采集区间",
  NO_APPROVED_TABLE: "请指定获批的副本探测小表",
  NO_HOST_MAPPING: "登记受信任主机的指标来源",
  NO_COLLECT_AUTH: "为监控身份核对采集权限",
  DENIED: "请核对采集身份的最小权限和凭据有效性",
  NO_BINDING: "请在集群管理中连接数据库",
};
export function remedy(v: string) {
  return v ? remedies[v] || "请核对来源连通性、字段及最后成功时间" : "";
}
export const unitNotes: Record<string, string> = {
  read_qps: "按审计统计业务查询和数据变更，含失败，排除采集和心跳",
  fe_queries: "本节点审计中的业务查询和数据变更，含失败，排除采集和心跳",
  read_Bps: "扫描字节增量 ÷ 有效秒数",
  stream_load_handled_qps: "BE 处理请求增量 ÷ 有效秒数",
  stream_load_received_Bps: "BE 接收字节增量 ÷ 有效秒数",
  cpu_pct: "忙时 ÷ 总 CPU 时间，主机按核加权",
  mem_pct: "主机已用 ÷ 总内存，按容量加权",
  connections: "同一时刻各 FE 的总数之和",
  latency_p95_ms: "优先使用完整分布，其次汇总审计样本",
};

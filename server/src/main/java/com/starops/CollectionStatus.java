package com.starops;

import static com.starops.J.*;

import java.util.*;

/** Report usable coverage separately from the native collector state used by alerts. */
final class CollectionStatus {
  static J describe(J r, String status, String note) {
    return r.with("displayStatus", status, "note", note);
  }

  static List<J> present(List<J> rows, J routes, J rates, J found, List<J> nodes) {
    List<String> fes =
        nodes.stream().filter(n -> n.s("kind").equals("FE")).map(n -> n.s("id")).toList();
    Set<String> active = new HashSet<>();
    for (J n : nodes) active.add(n.s("id"));
    List<J> current =
        rows.stream()
            .filter(r -> !r.s("target").matches("[0-9]+") || active.contains(r.s("target")))
            .toList();
    Set<String> normal = new HashSet<>();
    for (J v : current)
      if (v.s("status").equals("OK")) normal.add(v.s("key") + "@" + v.s("target"));
    boolean single =
        fes.size() == 1
            && rates.obj(fes.getFirst()).b("p95")
            && normal.contains("metrics@" + fes.getFirst());
    boolean log = normal.stream().anyMatch(k -> k.startsWith("audit@"));
    boolean imported = normal.contains("loads@cluster") || normal.contains("stream@cluster");
    for (J r : current) {
      String k = r.s("key"), target = r.s("target"), why = r.s("reasonCode"), state = r.s("status");
      if (state.equals("STALE")) {
        describe(r, "COLLECT_FAILED", "长时间未更新，请一键检测并检查连接");
        continue;
      }
      if (k.equals("latency_distribution") && why.equals("NO_DISTRIBUTION")) {
        J audit = rates.obj("auditLatency"), recent = audit.obj("recent");
        if (audit.b("failed")) {
          describe(r, "COLLECT_FAILED", "审计耗时汇总失败，请检查元数据库和采集日志");
          continue;
        }
        if (!recent.isEmpty()
            && recent.n("expected") == fes.size()
            && audit.s("topology").equals(hex(new TreeSet<>(fes)))
            && now() - ms(recent.s("stamp")) <= 915000) {
          boolean full = recent.b("verified");
          String coverage =
              recent.n("covered") == 0
                  ? "FE 来源未标记"
                  : recent.n("covered") + "/" + fes.size() + " FE 有样本";
          describe(
              r,
              full ? "OK" : "PARTIAL",
              (full ? "全 FE 审计 P95" : "审计样本 P95")
                  + " · "
                  + coverage
                  + " · "
                  + recent.n("samples")
                  + " 条");
          r.with("lastSuccessAt", iso(audit.n("at")), "lagSec", (now() - audit.n("at")) / 1000);
          continue;
        }
      }
      if (k.equals("latency_distribution") && why.equals("NO_DISTRIBUTION")) {
        if (single) {
          describe(r, "OK", "单 FE 直报成功查询 P95，无需分布表");
          current.stream()
              .filter(m -> m.s("key").equals("metrics") && m.s("target").equals(fes.getFirst()))
              .findFirst()
              .ifPresent(m -> r.putAll(m.only("lastSuccessAt lagSec")));
        } else if (fes.stream()
            .anyMatch(id -> rates.obj(id).b("p95") && normal.contains("metrics@" + id)))
          describe(r, "PARTIAL", "仅显示各 FE 的 P95 和最大值，接入所有 FE 审计后可自动汇总");
        else describe(r, "NOT_CONFIGURED", "暂无查询耗时，请检查 FE 指标、SQL 审计或完整分布表");
        continue;
      }
      if (k.equals("query_detail")
          && in(why, "NO_QUERY_DETAIL", "NO_COLLECT_AUTH")
          && (normal.contains("audit@cluster") || normal.contains("audit@" + target))) {
        describe(
            r,
            "PARTIAL",
            why.equals("NO_COLLECT_AUTH")
                ? "未授权读取 FE 查询明细，历史 SQL 已通过审计采集"
                : "FE 未返回明细，历史 SQL 已通过审计采集");
        continue;
      }
      if (k.equals("attempts") && why.equals("NO_ATTEMPT_TABLE") && imported) {
        describe(r, "PARTIAL", "可查看导入任务，统计客户端写入请求需接入请求表");
        continue;
      }
      if (k.equals("audit") && in(why, "NO_AUDIT_TABLE", "MISSING_AUDIT_FILE") && log) {
        describe(r, "PARTIAL", "部分 FE 缺少审计日志，请补齐日志来源");
        continue;
      }
      if (why.equals("HOST_PARTIAL")) {
        describe(r, "PARTIAL", "部分主机已采集，其余主机请配置 SSH");
        continue;
      }
      if (!state.equals("OK")) {
        describe(
            r,
            state.equals("UNSUPPORTED") || why.equals("MISSING_AUDIT_FILE")
                ? "NOT_CONFIGURED"
                : "COLLECT_FAILED",
            "");
        continue;
      }
      String note =
          switch (k) {
            case "connection_total" ->
                rates.obj(target).s("connection").equals("USERS") ? "按用户分项求和" : "FE 直报总数";
            case "audit" -> routes.obj("logs").s(target, found.s("auditTable", "FE 审计日志"));
            case "metrics" -> {
              J n =
                  nodes.stream().filter(row -> row.s("id").equals(target)).findFirst().orElse(j());
              J route = routes.obj("nodes").obj(Sources.endpoint(n));
              yield (route.b("docker") ? "容器映射 · " : "") + route.s("address");
            }
            case "host_metrics" -> {
              Set<String> sources = new LinkedHashSet<>();
              for (Object v : routes.obj("nodes").values()) {
                String machine = as(v).s("machine");
                if (!machine.isBlank())
                  sources.add(
                      machine.equals("LOCAL")
                          ? "本机直接采集"
                          : machine.startsWith("SSH ") ? "SSH 远程采集" : "主机指标端点");
              }
              yield String.join("、", sources);
            }
            case "replica_status" ->
                found.containsKey("checked")
                    ? "抽查 " + found.n("checked") + " 个副本，异常 " + found.n("abnormal") + " 个"
                    : "";
            case "latency_distribution" -> "集群 P95 · 完整耗时分布表";
            case "attempts" -> found.s("attemptTable");
            default -> "";
          };
      describe(r, "OK", note);
    }
    return current;
  }
}

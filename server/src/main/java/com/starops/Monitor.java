package com.starops;

import static com.starops.J.*;

import java.time.*;
import java.util.*;
import java.util.stream.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
class Monitor {
  @Autowired Db db;
  @Autowired Cluster cluster;
  @Autowired Governance gov;
  @Autowired Metrics metrics;
  static final String nodeSelect =
      """
select id,engine_id engineId,node_kind kind,host_name host,role_code role,alive_state state,alive_state='ONLINE' alive,
last_start startedAt,last_heartbeat lastHeartbeat,engine_version engineVersion,observed_at observedAt,version_no version,
approval_state approvalState,facts_json facts,timestampdiff(second,last_start,now()) uptimeSec,
(select test_state from ssh_target where node_id=n.id and enabled=1) sshState
from sr_node n where cluster_id=? and retired_at is null
""";

  List<J> inventory(String c) {
    J limits = gov.limits(c);
    boolean stale = cluster.get(c).s("status").equals("OFFLINE") && !cluster.cfg.mock();
    return db.rows(nodeSelect + " order by id", c).stream()
        .map(
            n -> {
              J facts = n.obj("facts");
              n.remove("facts");
              J a = facts.merge(n).with("id", n.s("id"), "name", facts.s("name", n.s("host")));
              a.putIfAbsent("displayAddress", n.s("host"));
              if (stale)
                a.with(
                    "state",
                    "UNKNOWN",
                    "alive",
                    null,
                    "cpuPct",
                    null,
                    "memPct",
                    null,
                    "diskPct",
                    null,
                    "uptimeSec",
                    null);
              List<String> warnings = new ArrayList<>();
              for (String k : List.of("cpuPct", "memPct", "diskPct"))
                if (a.containsKey(k) && a.num(k) >= limits.num(k)) warnings.add(k);
              return a.with("warnings", warnings);
            })
        .toList();
  }

  List<J> nodes(Request x) {
    return inventory(x.c).stream()
        .filter(
            n ->
                x.eq(n, "kind")
                    && x.matches(n.only("kind displayAddress host name role"))
                    && (!x.p.b("resourceWarning") || !n.strings("warnings").isEmpty()))
        .toList();
  }

  J node(String c, String id) {
    return found(inventory(c).stream().filter(n -> n.s("id").equals(id)).findFirst().orElse(null));
  }

  J nav(Request x) {
    J c = cluster.get(x.c);
    J r =
        j(
            "cluster",
            c,
            "asOf",
            time(),
            "partial",
            !c.s("status").equals("ONLINE"),
            "lastSuccessAt",
            c.get("lastSuccessAt"));
    if (x.can("alert.view"))
      r.put(
          "pendingAlerts",
          db.count(
              "select count(*) from alert_incident where cluster_id=? and state_code='OPEN'", x.c));
    if (x.can("task.view")) {
      var task =
          db.one(
              "select task_id from cluster_guard where cluster_id=? and task_id is not null", x.c);
      r.with(
          "activeTaskCount",
          task == null ? 0 : 1,
          "activeTaskId",
          task == null ? null : task.s("task_id"));
    }
    return r;
  }

  J digest(List<J> nodes, Request x) {
    J a = j("asOf", time(), "activeTasks", nav(x).get("activeTaskCount"));
    for (String kind : List.of("FE", "BE", "")) {
      var list = nodes.stream().filter(n -> kind.isEmpty() || kind.equals(n.s("kind"))).toList();
      a.with(
          kind.isEmpty() ? "online" : kind.toLowerCase() + "Online",
          list.stream().filter(n -> n.b("alive")).count(),
          kind.isEmpty() ? "total" : kind.toLowerCase() + "Total",
          list.size());
    }
    return a;
  }

  J capacity(String c) {
    J a =
        db.one(
            """
select a.total_bytes totalBytes,a.used_bytes usedBytes,a.free_bytes freeBytes,a.observed_at asOf,a.quality,
(select a.used_bytes-b.used_bytes from storage_sample b where b.cluster_id=a.cluster_id and b.target_key=a.target_key and b.topology_hash=a.topology_hash and b.quality='OK' and a.quality='OK' and b.observed_at between a.observed_at-interval 1442 minute and a.observed_at-interval 1440 minute order by b.observed_at desc limit 1) growth24hBytes
from storage_sample a where a.cluster_id=? and a.target_key='cluster' order by a.observed_at desc limit 1
""",
            c);
    if (a == null) a = j("quality", "GAP", "asOf", time());
    if (cluster.get(c).s("status").equals("OFFLINE")) a.put("quality", "STALE");
    return a.with("breakdown", "未拆分");
  }

  List<J> tables(Request x) {
    return db.doc(x.c, "storage").list("tables").stream()
        .filter(
            t -> x.matches(t) && (!x.p.containsKey("db") || t.s("database").equals(x.p.s("db"))))
        .sorted(Comparator.comparingLong((J r) -> r.n("dataBytes")).reversed())
        .toList();
  }

  List<J> charts(Request x, boolean overview) {
    List<String> keys =
        overview
            ? List.of("read_qps", "latency_p95_ms", "cpu_pct", "mem_pct")
            : x.p.get("metrics") instanceof List
                ? x.p.strings("metrics")
                : Arrays.asList(x.p.s("metrics", String.join(",", Metrics.eight)).split(","));
    valid(keys.size() <= 16);
    if (!overview && !x.p.s("nodeId", "cluster").equals("cluster")) x.require("node.view");
    return keys.stream()
        .distinct()
        .map(
            k ->
                metrics.series(
                    x, k, overview ? "cluster" : x.p.s("nodeId", "cluster")))
        .toList();
  }

  List<J> export(Request x, String d) {
    List<J> rows = new ArrayList<>();
    for (J chart : charts(x, d.equals("OVERVIEW"))) {
      J base = chart.only("metric semantics source unit nodeId");
      if (chart.list("points").isEmpty()) rows.add(base.with("quality", "UNSUPPORTED"));
      else for (J p : chart.list("points")) rows.add(base.copy().merge(p));
    }
    return rows;
  }

  Object handle(Request x, String op) {
    String c = x.c;
    switch (op) {
      case "getNav":
        return nav(x);
      case "getNodes":
        return x.page(nodes(x));
      case "getNodesSummary":
        return digest(inventory(c), x);
      case "getNodesNid":
        {
          J n = node(c, x.id);
          return j(
              "node",
              n,
              "cpuTrend",
              x.can("performance.view") ? metrics.series(x, "cpu_pct", x.id) : null,
              "engineVersion",
              n.get("engineVersion"),
              "lastHeartbeat",
              n.get("lastHeartbeat"));
        }
      case "getNodesNidConfig":
        {
          J n = node(c, x.id);
          return n.with("processRole", n.s("role"));
        }
      case "getMetrics":
        return charts(x, false);
      case "getOverviewMetric":
        {
          String k = x.p.s("metric");
          J trend = metrics.series(x, k, "cluster");
          return j(
              "metric",
              k,
              "trend",
              trend,
              "explanation",
              trend.s("semantics"),
              "links",
              List.of(j("module", "performance")));
        }
      case "getOverview":
        {
          List<J> nodes = inventory(c),
              series =
                  List.of("read_qps", "latency_p95_ms", "cpu_pct", "mem_pct").stream()
                      .map(k -> metrics.series(x, k, "cluster"))
                      .toList();
          List<J> trend =
              x.can("performance.view")
                  ? List.of(
                      series.get(0),
                      series.get(1),
                      metrics.series(x, "stream_load_received_Bps", "cluster"),
                      metrics.series(x, "connections", "cluster"))
                  : List.of();
          if (!x.can("performance.view"))
            for (J chart : series) chart.with("points", List.of());
          return digest(nodes, x)
              .with(
                  "nav",
                  nav(x),
                  "kpis",
                  series,
                  "trend",
                  trend,
                  "capacity",
                  capacity(c),
                  "topNodes",
                  nodes.stream()
                      .sorted(Comparator.comparingDouble((J r) -> r.num("cpuPct")).reversed())
                      .limit(6)
                      .toList(),
                  "activeAlerts",
                  x.can("alert.view")
                      ? gov.incidents(x).stream()
                          .filter(r -> !r.s("state").equals("CLOSED"))
                          .limit(5)
                          .toList()
                      : null,
                  "scopeNotes",
                  List.of(cluster.cfg.mock() ? "合成样本" : "Stream Load 含失败请求，接收字节不等于成功写入量"));
        }
      case "getStorage":
        return x.page(tables(x));
      case "getStorageSummary":
        return j(
            "capacity",
            capacity(c),
            "disks",
            inventory(c).stream()
                .filter(n -> n.s("kind").equals("BE"))
                .map(
                    n ->
                        n.with(
                            "nodeId",
                            n.s("id"),
                            "usedBytes",
                            n.containsKey("totalBytes")
                                ? n.n("totalBytes") - n.n("freeBytes")
                                : null,
                            "usedPct",
                            n.get("diskPct"),
                            "quality",
                            n.b("alive") ? "OK" : "STALE"))
                .toList(),
            "topTables",
            tables(x).stream().limit(5).toList());
      case "getStorageOidPartitions":
        J parts = db.doc(c, "storage").obj("parts");
        found(parts.get(x.id));
        return x.page(parts.list(x.id));
      default:
        throw fail(404, "无此操作");
    }
  }
}

package com.starops;

import static com.starops.J.*;
import static com.starops.StarRocks3322Adapter.*;

import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.regex.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class Desk {
  @Autowired Settings cfg;
  @Autowired Db db;
  @Autowired StarRocks3322Adapter sr;
  @Autowired Cluster cluster;
  @Autowired Monitor monitor;
  @Autowired PollScheduler poll;
  @Autowired Studio studio;
  @Autowired Queries queries;
  @Autowired Governance gov;
  @Autowired Hosts hosts;

  Properties monitorAccount(String c) {
    var binding =
        db.one(
            "select provider_ref ref from secret_binding where purpose='MONITOR' and cluster_id=?"
                + " and enabled=1 order by rotated_at desc limit 1",
            c);
    check(binding != null, 422, "未绑定监控凭据");
    Properties account = cluster.web.read(c, binding.s("ref"));
    J data = db.doc(c, Sources.DOC);
    if (!data.isEmpty()) Sources.apply(account, cluster.web.unseal("sources/" + c, data));
    J routes = db.doc(c, "collection.routes");
    for (String key : routes.obj("nodes").keySet()) {
      J route = routes.obj("nodes").obj(key);
      if (!account.containsKey("override." + key)
          && route.b("docker")
          && !route.s("address").isBlank()) {
        account.setProperty(key, route.s("address"));
        account.setProperty("anonymous." + key, "true");
      }
    }
    return account;
  }

  List<String> seeds(String c) {
    return parse("{\"v\":" + cluster.get(c).s("seeds") + "}").strings("v");
  }

  J handle(Request x, String op) {
    String c = x.c;
    try {
      J r =
          switch (op) {
            case "getDeskScene" -> scene(x);
            case "postDeskDownload" -> {
              if (x.b.b("logs")) x.require("node.logs");
              if (x.b.b("metrics")) x.require("performance.view");
              if (x.b.b("nodes")) x.require("node.view");
              valid(x.b.s("previewId").matches("[0-9a-f-]{32,36}"));
              x.detail.merge(x.b);
              yield j("ready", true);
            }
            case "postDeskResult" -> {
              valid(x.b.s("queryId").matches("[0-9a-fA-F-]{32,36}"));
              check(
                  db.count(
                          "select count(*) from editor_history where cluster_id=? and actor_id=?"
                              + " and query_id=? and status='SUCCESS'",
                          x.c,
                          x.uid(),
                          x.b.s("queryId"))
                      > 0,
                  404,
                  "记录不可用");
              x.detail.with("queryId", x.b.s("queryId"));
              yield j("ready", true);
            }
            case "postDeskDiscovery" -> discover(x);
            case "getDeskRuntime" -> runtime(x);
            case "getDeskHosts" -> machines(c);
            case "getDeskActivity" -> activity(x);
            case "getDeskTraces" -> traces(x);
            case "getDeskCheck", "postDeskCheck" -> checks(x);
            case "getDeskSilence", "putDeskSilence" -> silence(x);
            case "getDeskLogs" -> logs(x);
            case "getDeskHistory" -> studio.history(x, () -> monitorAccount(c));
            case "getDeskHints" -> studio.hints(x, seeds(c).getFirst(), monitorAccount(c));
            case "getDeskSessions", "postDeskStopQuery", "postDeskDisconnect" -> sessions(x);
            case "getDeskBusiness" -> studio.business(x, seeds(c).getFirst());
            case "postDeskRun" -> studio.run(x, seeds(c).getFirst(), monitorAccount(c));
            default -> {
              if (cfg.mock()) yield j("message", "模拟环境未连接真实引擎，请在 LIVE 集群核对", "items", List.of());
              var p = monitorAccount(c);
              try (var conn = sr.connect(seeds(c).getFirst(), p)) {
                yield switch (op) {
                  case "getDeskInventory" -> inventory(c, conn, p);
                  case "getDeskParameters" -> parameters(x, conn, p);
                  case "getDeskCatalog" -> catalog(x, conn);
                  case "getDeskGroups" -> groups(conn);
                  case "getDeskIdentity" -> identity(conn, p);
                  default -> throw fail(404, "未知功能");
                };
              }
            }
          };
      return r.with("asOf", time(), "requestId", x.req);
    } catch (Fault e) {
      throw e;
    } catch (Exception e) {
      throw fail(422, "无法读取来源，请检查直连地址、权限、字段及超时 · " + e.getClass().getSimpleName());
    }
  }

  J scene(Request x) {
    String id = x.p.s("incident");
    valid(id.matches("[0-9]{1,18}"));
    J alert = gov.incident(x.c, id);
    long t = ms(alert.s("lastAt"));
    J result =
        j(
            "at",
            alert.s("lastAt"),
            "key",
            alert.list("triggerEvidence").isEmpty()
                ? ""
                : alert.list("triggerEvidence").getFirst().s("key"));
    List<J> candidates =
        monitor.inventory(x.c).stream()
            .filter(
                n ->
                    n.s("name").equals(alert.s("object"))
                        || (n.s("kind") + " #" + n.s("id")).equals(alert.s("object")))
            .filter(n -> n.s("startedAt").isBlank() || ms(n.s("startedAt")) <= t)
            .toList();
    String nid = candidates.size() == 1 && x.can("node.view") ? candidates.getFirst().s("id") : "";
    result.with("nodeId", nid);
    if (x.can("task.view"))
      result.with(
          "tasks",
          db.rows(
              "select t.id taskId,t.task_kind kind,t.state_code state,s.node_id nodeId,t.created_at"
                  + " startedAt from op_task t left join op_step s on s.task_id=t.id where"
                  + " t.cluster_id=? and t.created_at<=? and (t.ended_at is null or t.ended_at>=?)"
                  + " order by t.id desc limit 100",
              x.c,
              ts(t + 900000),
              ts(t - 900000)));
    if (x.can("sql.view")) {
      var linked =
          nid.isEmpty()
              ? Set.<String>of()
              : new HashSet<>(
                  db.sql.queryForList(
                      "select execution_id from query_node_link where cluster_id=? and node_id=?",
                      String.class,
                      x.c,
                      nid));
      x.p = j("from", iso(t - 900000), "to", iso(t + 900000));
      var visible =
          java.util.stream.Stream.concat(
                  queries.filtered(x, true).stream(), queries.filtered(x, false).stream())
              .filter(
                  q ->
                      !q.s("startedAt").isBlank()
                          && ms(q.s("startedAt")) >= t - 900000
                          && ms(q.s("startedAt")) <= t + 900000)
              .limit(200)
              .map(q -> q.with("linkBasis", linked.contains(q.s("id")) ? "已核实参与" : "同期观察"))
              .toList();
      result.with("queries", visible);
    }
    return result;
  }

  static Map<String, String> runningQueries(Connection conn) throws SQLException {
    var ids = new HashMap<String, String>();
    for (var row : query(conn, SqlSource.MARKER + "show proc '/current_queries'")) {
      String id = row.s("connectionid"), queryId = row.s("queryid");
      if (!id.isBlank() && !queryId.isBlank()) ids.merge(id, queryId, (a, b) -> "");
    }
    return ids;
  }

  // 同一连接可能已经执行下一条 SQL。把来源、客户端端口、建连时间和当前查询一起核对。
  static String sessionKey(String cluster, J fe, J row, String active) {
    if (!row.s("id").matches("[0-9]{1,18}")
        || row.s("user").isBlank()
        || row.s("connectionstarttime").isBlank()
        || row.s("host").isBlank()
        || row.s("info").stripLeading().startsWith(SqlSource.MARKER)) return "";
    return hex(
        List.of(
            cluster,
            fe.s("seed"),
            fe.s("id"),
            fe.s("generation"),
            row.s("id"),
            row.s("user"),
            row.s("host"),
            row.s("connectionstarttime"),
            row.s("command"),
            row.s("db"),
            active,
            row.s("info")));
  }

  static J applySession(Request x, Connection conn, J row, String active, String key) {
    boolean stop = x.op.equals("postDeskStopQuery");
    check(!key.isBlank() && key.equals(x.b.s("sessionKey")), 409, "连接或查询已变化，请刷新后重新确认");
    if (stop)
      check(row.s("command").equals("Query") && !active.isBlank(), 409, "当前查询已结束或无法确认查询 ID");
    x.detail.with(
        "account", row.s("user"), "queryId", active, "since", row.s("connectionstarttime"));
    try (Statement stmt = conn.createStatement()) {
      stmt.execute((stop ? "KILL QUERY " : "KILL CONNECTION ") + row.s("id"));
    } catch (SQLException e) {
      throw fail(422, "操作未确认，请刷新会话并检查集群账号的操作权限");
    }
    return j("message", stop ? "已发送停止查询指令，保留连接" : "已发送断开连接指令");
  }

  J sessions(Request x) {
    check(x.admin() || in(x.grant.s("scopeMode"), "ALL", "ACCOUNT"), 403, "连接没有完整引用库信息，需账号或全量范围");
    boolean action = in(x.op, "postDeskStopQuery", "postDeskDisconnect");
    if (action) {
      check(!cfg.mock(), 422, "模拟环境不支持会话操作");
      check(x.b.b("confirmed"), 400, "请先确认会话操作");
      x.detail.with("fe", x.b.s("fe"), "connectionId", x.b.s("connectionId"));
    }
    if (cfg.mock()) return j("items", List.of(), "message", "模拟环境没有实际连接");
    var p = monitorAccount(x.c);
    var entries = seeds(x.c);
    var fes = poll.frontends(x.c);
    List<J> advertised = List.of();
    if (fes.size() > 1
        && p instanceof WebMonitor.Account account
        && fes.stream().anyMatch(fe -> !fe.b("recent"))) {
      for (String entry : entries) {
        try (var conn = sr.connect(entry, p)) {
          var topology = sr.sessionQuery(conn, "SHOW FRONTENDS");
          if (!topology.isEmpty()
              && topology.stream().allMatch(r -> account.clusterId.equals(r.s("clusterid")))) {
            advertised = topology;
            break;
          }
        } catch (SQLException ignored) {
          // 下一个已绑定的入口可能仍可用。
        }
      }
    }
    var targets = PollScheduler.sessionTargets(fes, entries, p, advertised);
    if (action) {
      var target =
          targets.stream()
              .filter(fe -> fe.s("id").equals(x.b.s("fe")))
              .findFirst()
              .orElseThrow(() -> fail(409, "无法核实目标 FE，请刷新会话后重试"));
      J result = sessionSnapshot(x, target, p, true);
      check(!result.s("message").isBlank(), 409, "连接已结束或无法核实目标 FE，请刷新后重试");
      return result;
    }
    List<J> items = new ArrayList<>();
    List<String> warnings = new ArrayList<>();
    var snapshots = Sources.parallel(targets, fe -> sessionSnapshot(x, fe, p, false));
    int covered = 0;
    for (J snapshot : snapshots) {
      if (snapshot.b("ready")) covered++;
      items.addAll(snapshot.list("items"));
      warnings.addAll(snapshot.strings("warnings"));
    }
    for (var fe : fes)
      if (targets.stream().noneMatch(n -> n.s("id").equals(fe.s("id"))))
        warnings.add("FE " + fe.s("host") + " 未能核对查询地址，请检查入口和集群拓扑");
    boolean proxy = false;
    if (covered == 0 && fes.size() != 1) {
      // 仅在所有目标均不可达时展示代理快照。代理可能切换后端，不能按局部连接号执行操作。
      for (String entry : entries) {
        J snapshot =
            sessionSnapshot(
                x, j("seed", entry, "id", "代理入口", "host", "代理入口", "proxy", true), p, false);
        if (!snapshot.b("ready")) continue;
        items.addAll(snapshot.list("items"));
        proxy = true;
        warnings.add("仅显示代理入口快照，暂不能操作。请检查平台到各 FE 查询端口的网络和账号权限。");
        break;
      }
    }
    return j(
        "items",
        items,
        "nodes",
        fes.stream().map(fe -> fe.only("id host")).toList(),
        "scope",
        proxy ? "入口快照" : covered + " / " + fes.size() + " FE",
        "ready",
        covered > 0 || proxy,
        "warnings",
        warnings,
        "partial",
        proxy || !warnings.isEmpty() || covered != fes.size(),
        "message",
        covered == 0 && !proxy ? "未能读取会话" : "当前没有可见的客户端连接");
  }

  J sessionSnapshot(Request x, J fe, Properties p, boolean action) {
    List<J> items = new ArrayList<>();
    List<String> w = new ArrayList<>();
    try (var conn = sr.connectFe(fe, p, false)) {
      String self = sr.sessionQuery(conn, "select connection_id() as cid").getFirst().s("cid");
      if (!sr.sessionQuery(conn, "show variables like 'forward_to_leader'").stream()
          .anyMatch(r -> in(r.s("value").toLowerCase(), "false", "0", "off"))) {
        w.add(fe.s("id") + " 无法确认会话来源，请检查 forward_to_leader");
        return j("warnings", w);
      }
      var rows = sr.sessionQuery(conn, "show processlist");

      Map<String, String> queries = Map.of();
      if ((action || x.can("sql.cancel") || x.can("sql.disconnect"))
          && rows.stream()
              .anyMatch(r -> !r.s("id").equals(self) && r.s("command").equals("Query"))) {
        try {
          queries = runningQueries(conn);
        } catch (SQLException e) {
          w.add("无法确认查询 ID，暂不能停止查询");
        }
      }
      if (rows.size() >= 5000) w.add("达到单 FE 5000 行采样上限");
      for (J a : rows) {
        if (a.s("id").equals(self)
            || !x.admin() && !Queries.allowed(x.grant, j("account", a.s("user")))) continue;
        String active = a.s("command").equals("Query") ? queries.getOrDefault(a.s("id"), "") : "";
        String key = sessionKey(x.c, fe, a, active);
        if (action) {
          if (a.s("id").equals(x.b.s("connectionId"))) {
            x.detail.with("feAddress", fe.s("host"));
            return applySession(x, conn, a, active, key);
          }
          continue;
        }
        items.add(
            j(
                "sessionKey",
                !fe.b("proxy") && (x.can("sql.cancel") || x.can("sql.disconnect")) ? key : null,
                "activeQuery",
                active.isBlank() ? null : active,
                "id",
                fe.s("id") + "/" + fe.s("generation") + "/" + a.s("id"),
                "clientMasked",
                x.admin() ? a.s("host").replaceFirst("[.:][^.:]+:[0-9]+$", ".***") : null,
                "connectionId",
                a.s("id"),
                "fe",
                fe.s("id"),
                "host",
                fe.s("host"),
                "generation",
                fe.s("generation"),
                "account",
                a.s("user"),
                "database",
                a.s("db"),
                "command",
                a.s("command"),
                "state",
                a.s("state"),
                "ageSec",
                a.n("time"),
                "since",
                a.s("connectionstarttime"),
                "observedAt",
                time()));
      }

      if (action) throw fail(409, "会话已结束或当前账号不可见，请刷新后重试");
      return j("ready", true, "items", items, "warnings", w);
    } catch (Exception e) {
      if (action) {
        if (e instanceof Fault fault) throw fault;
        throw fail(422, "无法核实目标 FE，请检查查询端口和账号权限");
      }
      return j("warnings", List.of("FE " + fe.s("seed") + " 会话读取失败，请检查网络、集群身份和 PROCESS 权限"));
    }
  }

  J groups(Connection conn) throws Exception {
    return j(
        "items",
        query(conn, "show resource groups all").stream()
            .map(
                r ->
                    j(
                        "id",
                        r.s("id"),
                        "name",
                        r.s("name"),
                        "cpu",
                        r.s("cpu_weight"),
                        "memory",
                        r.s("mem_limit"),
                        "value",
                        r.s("concurrency_limit"),
                        "disk",
                        r.s("spill_mem_limit_threshold"),
                        "note",
                        r.s("big_query_scan_rows_limit"),
                        "priority",
                        r.s("exclusive_cpu_cores")))
            .distinct()
            .toList());
  }

  J identity(Connection conn, Properties p) throws Exception {
    var list = new ArrayList<J>();
    query(conn, "show roles")
        .forEach(
            r ->
                list.add(
                    j(
                        "type",
                        "可见角色",
                        "name",
                        r.s("name"),
                        "source",
                        r.b("builtin") ? "内置" : "自定义")));
    query(conn, "show grants")
        .forEach(
            r ->
                list.add(
                    j(
                        "type",
                        "当前采集身份",
                        "name",
                        r.s("useridentity"),
                        "source",
                        "SHOW GRANTS",
                        "permission",
                        r.s("grants").matches("(?i)^grant [a-z0-9_ .,\u0060@\u0027*%:-]+$")
                            ? r.s("grants")
                            : "已隐藏特殊授权文本")));
    return j(
        "items",
        list,
        "identity",
        p.getProperty("user"),
        "message",
        "角色可见不代表持有。当前连接授权以引擎返回为准，未展开继承链。");
  }

  J catalog(Request x, Connection conn) throws Exception {
    boolean all = x.admin() || x.grant.s("scopeMode").equals("ALL");
    check(all || x.grant.s("scopeMode").equals("DB"), 403, "对象目录需要库或全量范围");
    String cat = x.p.s("catalog"), schema = x.p.s("db"), table = x.p.s("table");
    var items = new ArrayList<J>();
    valid(!cat.isEmpty() || schema.isEmpty());
    valid(!schema.isEmpty() || table.isEmpty());
    if (cat.isEmpty()) {
      for (var r : query(conn, "show catalogs"))
        if (all || r.s("catalog").equals("default_catalog"))
          items.add(j("name", r.s("catalog"), "type", r.s("type")));
    } else {
      check(all || cat.equals("default_catalog"), 403, "仅可见默认目录授权库");
      if (!cat.equals("default_catalog")) query(conn, "set catalog " + ident(cat));
      if (schema.isEmpty()) {
        for (var r : query(conn, "show databases")) {
          String name = r.values().iterator().next().toString();
          if (all || x.grant.strings("values").contains(name))
            items.add(j("name", name, "type", "DATABASE"));
        }
      } else {
        check(all || x.grant.strings("values").contains(schema), 403, "未授权数据库");
        if (table.isEmpty()) {
          for (var r : query(conn, "show full tables from " + ident(schema)))
            items.add(
                j("name", r.values().iterator().next().toString(), "type", r.s("table_type")));
          if (cat.equals("default_catalog"))
            try {
              for (var mv : query(conn, "show materialized views from " + ident(schema))) {
                String name = mv.s("name");
                if (name.isBlank()) continue;
                items.removeIf(a -> a.s("name").equals(name));
                items.add(j("name", name, "type", "MATERIALIZED VIEW"));
              }
            } catch (SQLException ignored) {
            }
          if (cat.equals("default_catalog")) {
            var comments = Studio.tableComments(conn, schema);
            for (J row : items) {
              String label = comments.get(row.s("name"));
              if (label != null) row.with("tableComment", label);
            }
          }
        } else {
          String name = ident(schema) + "." + ident(table);
          List<J> fields;
          if (cat.equals("default_catalog")) {
            try {
              fields = query(conn, "show full columns from " + name);
            } catch (SQLException unsupported) {
              fields = query(conn, "desc " + name);
            }
          } else fields = query(conn, "desc " + name);
          for (var r : fields)
            items.add(
                j(
                    "name",
                    r.s("field"),
                    "columnComment",
                    safe(r.s("comment").strip()),
                    "type",
                    r.s("type"),
                    "key",
                    r.s("key"),
                    "value",
                    r.s("null"),
                    "note",
                    r.s("extra")));
        }
      }
    }
    return j("items", items, "partial", items.size() >= 5000);
  }

  J machines(String c) {
    J snap = db.doc(c, "machines"), all = snap.obj("hosts");
    var list = new ArrayList<J>();
    if (!all.isEmpty()) {
      Properties p = monitorAccount(c);
      for (String k : all.keySet()) {
        J a = all.obj(k);
        var nodes =
            monitor.inventory(c).stream()
                .filter(
                    n ->
                        k.equals(
                            snap.obj("mapping")
                                .s(n.s("host"), p.getProperty("machine." + n.s("host")))))
                .map(n -> n.s("name"))
                .toList();
        list.add(
            j(
                "endpoint",
                k,
                "name",
                String.join("、", nodes),
                "cores",
                a.get("cores"),
                "total",
                a.get("total"),
                "available",
                a.get("available"),
                "cpuPct",
                a.get("cpu_pct"),
                "memPct",
                a.get("mem_pct"),
                "observedAt",
                iso(snap.n("at"))));
      }
    }
    return j(
        "items",
        list,
        "message",
        list.isEmpty()
            ? "暂无物理主机数据，请检查主机采集源和节点映射。数据库账号仅可读取引擎数据。"
            : "按采集端点去重，CPU 需要连续两次采样，内存按可用量计算。");
  }

  List<J> topology(Connection conn) throws Exception {
    List<J> list = new ArrayList<>();
    for (boolean fe : List.of(true, false))
      for (var r : query(conn, fe ? "show frontends" : "show backends")) {
        var n = node(r, fe, BEIJING);
        list.add(
            n.with("state", n.b("alive") ? "ONLINE" : "OFFLINE", "build", n.s("engineVersion")));
      }
    return list;
  }

  String endpoint(Properties p, J n) {
    return p.getProperty(n.s("kind").toLowerCase() + "." + n.s("host"));
  }

  J discover(Request x) throws Exception {
    String seed = x.b.s("seed");
    List<String> addresses =
        x.b.containsKey("seedAddresses") ? x.b.strings("seedAddresses") : List.of(seed);
    valid(
        !addresses.isEmpty()
            && seed.equals(addresses.getFirst())
            && addresses.stream().allMatch(Settings::validSeed));
    if (x.b.containsKey("connection") || x.b.b("reuseConnection")) {
      valid(!x.b.containsKey("alias"));
      String existing = x.b.s("existingId");
      if (!existing.isEmpty()) valid(cluster.get(existing).b("webMonitor"));
      return cluster.web.preview(
          addresses,
          cluster.web.login(existing, x.b, addresses),
          x.b.s("timezone", BEIJING.getId()),
          existing,
          x.b.n("sshPort"));
    }
    cfg.requireApproved(addresses);
    valid(!x.b.s("alias").startsWith("fleet_"));
    Properties p = cfg.secret(x.b.s("alias"));
    var list = new ArrayList<J>();
    var nodes = new ArrayList<J>();
    try (var conn = sr.connect(seed, p)) {
      list.add(j("name", "数据库入口", "status", "PASS", "target", seed));
      nodes.addAll(topology(conn));
      list.add(
          j("name", "拓扑", "status", nodes.isEmpty() ? "UNKNOWN" : "PASS", "count", nodes.size()));
      for (var n : nodes) {
        String addr = endpoint(p, n);
        boolean ok = false;
        try {
          ok = addr != null && sr.fetch(addr, "/metrics", null).contains("starrocks_");
        } catch (Exception ignored) {
        }
        list.add(
            j(
                "name",
                "指标 · " + n.s("name"),
                "status",
                ok ? "PASS" : "UNKNOWN",
                "note",
                ok ? "已读取" : addr == null ? "未登记端点" : "检查映射和网络"));
      }
      for (String sql :
          List.of("show processlist", "show grants", "show proc '/current_queries'")) {
        boolean ok = true;
        try {
          query(conn, sql);
        } catch (SQLException e) {
          ok = false;
        }
        list.add(j("name", sql, "status", ok ? "PASS" : "UNKNOWN", "note", "仅验证可执行，不保证全量可见"));
      }
      String audit = p.getProperty("auditTable", "");
      String state = "未登记审计表";
      if (!audit.isBlank()) {
        try {
          String[] a = audit.split("\\.");
          valid(a.length == 2);
          query(conn, "select 1 from " + ident(a[0]) + "." + ident(a[1]) + " limit 1");
          state = "PASS";
        } catch (Exception e) {
          state = "检查表名及 SELECT 权限";
        }
      }
      list.add(j("name", "审计来源", "status", state));
    } catch (SQLException e) {
      list.add(
          j(
              "name",
              list.isEmpty() ? "数据库入口" : "拓扑",
              "status",
              "FAILED",
              "note",
              "核对账号、白名单、端口与 SHOW 权限"));
    }
    return j("items", list, "nodes", nodes, "ready", !nodes.isEmpty(), "message", "仅预览，不写入资产或自动审批");
  }

  static String displayAddress(String host, String mapped) {
    if (host.matches("[0-9.]+") || host.contains(":") || !Settings.validSeed(mapped)) return host;
    String address = mapped.split(":")[0];
    return address.matches("[0-9.]+") ? address : host;
  }

  J inventory(String c, Connection conn, Properties p) throws Exception {
    List<J> old = new ArrayList<>(monitor.inventory(c)), out = topology(conn);
    for (J r : out) {
      r.with("name", displayAddress(r.s("host"), endpoint(p, r)));
      J n =
          old.stream()
              .filter(
                  v -> v.s("kind").equals(r.s("kind")) && r.s("engineId").equals(v.s("engineId")))
              .findFirst()
              .orElse(null);
      if (n == null) r.with("change", "新增节点");
      else {
        old.remove(n);
        r.with(
            "id",
            n.s("id"),
            "before",
            n.s("host"),
            "change",
            !n.s("host").equals(r.s("host"))
                ? "地址变化"
                : !n.s("state").equals(r.s("state")) ? "状态变化" : "一致");
      }
    }
    for (J n : old)
      out.add(
          n.only("id kind engineId")
              .with("name", n.s("host"), "before", n.s("host"), "change", "本次未发现"));
    for (J n :
        db.rows(
            "select id,engine_id engineId,node_kind kind,host_name `before` from sr_node where"
                + " retired_at is not null and cluster_id=? order by retired_at desc limit 100",
            c)) out.add(n.with("name", n.s("before"), "change", "已退役"));
    String mode = "未知";
    try {
      mode = query(conn, "admin show frontend config like 'run_mode'").getFirst().s("value");
    } catch (Exception ignored) {
    }
    if (mode.equals("shared_data"))
      for (var n : query(conn, "show compute nodes"))
        out.add(
            j(
                "kind",
                "CN",
                "host",
                n.s("ip"),
                "name",
                n.s("computenodeid"),
                "state",
                n.s("alive"),
                "change",
                "计算节点 · 仅发现"));
    if (mode.equals("shared_data"))
      try {
        for (var volume : query(conn, "show storage volumes"))
          out.add(
              j(
                  "kind",
                  "存储卷",
                  "name",
                  volume.values().iterator().next().toString(),
                  "change",
                  "存储服务 · 仅发现"));
      } catch (SQLException e) {
        out.add(j("kind", "存储卷", "change", "当前构建或授权无法列出存储卷"));
      }
    return j("items", out, "mode", mode);
  }

  static final Set<String> keys =
      Set.of(
          "query_port",
          "http_port",
          "edit_log_port",
          "rpc_port",
          "run_mode",
          "qe_max_connection",
          "max_connections",
          "sys_log_level",
          "audit_log_roll_num",
          "max_running_txn_num_per_db",
          "be_port",
          "webserver_port",
          "brpc_port",
          "heartbeat_service_port",
          "mem_limit",
          "pipeline_exec_thread_pool_thread_num",
          "storage_page_cache_limit",
          "disable_storage_page_cache",
          "compaction_num_threads_per_disk",
          "streaming_load_max_mb",
          "max_compaction_concurrency",
          "tablet_worker_count",
          "query_cache_capacity");

  J parameters(Request x, Connection conn, Properties p) throws Exception {
    String c = x.c, id = x.p.s("nodeId");
    var nodes = monitor.inventory(c);
    check(!nodes.isEmpty(), 422, "未发现节点，请先检查拓扑采集");
    J current = monitor.node(c, id.isBlank() ? nodes.getFirst().s("id") : id);
    boolean fe = current.s("kind").equals("FE");
    List<J> list = new ArrayList<>();
    List<String> w = new ArrayList<>();
    var be =
        fe
            ? List.<J>of()
            : query(
                conn,
                "select BE_ID,NAME,VALUE,MUTABLE from information_schema.be_configs where NAME in"
                    + " ('"
                    + String.join("','", keys)
                    + "')");
    J ref = j();
    String at = time();
    for (J n : nodes) {
      if (!n.s("kind").equals(current.s("kind"))) continue;
      List<J> rows = be;
      if (fe) {
        String seed = p.getProperty("jdbc." + n.s("host"), n.s("host") + ":" + n.s("queryPort"));
        try (var direct = sr.connect(seed, p)) {
          rows = query(direct, "admin show frontend config");
        } catch (Exception e) {
          w.add(n.s("name") + " 未批准直连或缺少配置权限");
          continue;
        }
      }
      String doc = "params." + n.s("id");
      J hist = db.doc(c, doc), values = j();
      for (var a : rows) {
        String key = a.s(fe ? "key" : "name");
        if (!keys.contains(key) || !fe && !a.s("be_id").equals(n.s("engineId"))) continue;
        values.with(key, a.s("value"));
        list.add(
            j(
                "name",
                n.s("name"),
                "id",
                n.s("id"),
                "key",
                key,
                "value",
                a.s("value"),
                "before",
                hist.obj("values").get(key),
                "since",
                hist.s("at"),
                "at",
                at,
                "restart",
                a.b(fe ? "ismutable" : "mutable") ? "可动态调整" : "通常需重启，核对版本"));
      }
      if (values.isEmpty()) {
        w.add(n.s("name") + " 未返回允许展示的参数");
        continue;
      }
      if (n.s("id").equals(current.s("id"))) ref = values;
      if (!values.equals(hist.obj("values")))
        db.save(c, doc, j("values", values, "at", at, "prior", hist.only("values at")));
      else if (hist.containsKey("prior"))
        for (J row : list)
          if (row.s("id").equals(n.s("id")))
            row.with(
                "before",
                hist.obj("prior").obj("values").get(row.s("key")),
                "since",
                hist.obj("prior").s("at"));
    }
    for (J r : list)
      r.with(
          "change",
          !ref.containsKey(r.s("key"))
              ? "缺基准"
              : !ref.s(r.s("key")).equals(r.s("value"))
                  ? "同类差异"
                  : r.containsKey("before") && !r.s("before").equals(r.s("value")) ? "历史变化" : "一致");
    return j(
        "items",
        list,
        "warnings",
        w,
        "message",
        "以 " + current.s("name") + " 为基准，仅展示安全清单。按节点保留最近两个不同快照。");
  }

  J runtime(Request x) {
    var cl = cluster.get(x.c);
    List<J> rows = new ArrayList<>();
    if (x.can("settings.view")) {
      rows.add(
          j("source", "浏览器", "target", "StarOps", "endpoint", x.origin(cfg), "state", "ONLINE"));
      rows.add(
          j(
              "source",
              "StarOps",
              "target",
              "MySQL",
              "state",
              db.count("select 1") == 1 ? "ONLINE" : "UNKNOWN"));
      if (!cfg.mock())
        try {
          Properties props = monitorAccount(x.c);
          Map<String, J> latest = new HashMap<>();
          for (J sample :
              db.rows(
                  "select target_key nodeId,last_attempt lastAttemptAt,last_error reason from"
                      + " collector_state where cluster_id=? and collector_key='metrics'",
                  x.c)) latest.put(sample.s("nodeId"), sample);
          for (J n : monitor.inventory(x.c)) {
            J sample = latest.getOrDefault(n.s("id"), j());
            String address = endpoint(props, n);
            if (address != null && address.matches("[A-Za-z0-9.-]+:[0-9]{1,5}"))
              rows.add(
                  j(
                      "source",
                      "StarOps",
                      "target",
                      n.s("kind") + " · " + displayAddress(n.s("host"), address),
                      "endpoint",
                      address + "/metrics",
                      "lastAttemptAt",
                      sample.get("lastAttemptAt"),
                      "reason",
                      sample.get("reason"),
                      "state",
                      sample.isEmpty() ? "待采集" : sample.s("reason").isEmpty() ? "OK" : "GAP"));
          }
        } catch (Fault ignored) {
        }
      rows.addAll(
          db.rows(
              "select collector_key source,target_key target,started_at startedAt,ended_at"
                  + " until,reason_code reason,status_code state from collector_gap where"
                  + " cluster_id=? order by id desc limit 50",
              x.c));
      rows.addAll(
          db.rows(
              "select if(collector_key='jdbc','FE JDBC',collector_key) source,target_key"
                  + " target,if(collector_key='jdbc',target_key,null) endpoint,last_ok"
                  + " lastSuccessAt,last_attempt lastAttemptAt,last_error reason,case when"
                  + " last_error is null then 'OK' when last_error='DENIED' then 'DENIED' when"
                  + " left(last_error,3)='NO_' and last_error not in"
                  + " ('NO_EVIDENCE','NO_SAMPLE','NO_TOPOLOGY') then 'UNSUPPORTED' else 'GAP' end"
                  + " state from collector_state where cluster_id=? order by last_attempt desc",
              x.c));
      rows.addAll(
          db.rows(
              "select feature_key source,target_key target,result_code state,reason_code"
                  + " reason,checked_at lastAttemptAt from capability where cluster_id=?",
              x.c));
    }
    return j(
        "items",
        rows,
        "identity",
        x.user.s("username"),
        "scope",
        x.grant.s("scopeMode") + " " + String.join(", ", x.grant.strings("values")),
        "mode",
        cfg.mode(),
        "version",
        "1.9.31",
        "cluster",
        cl.s("name"),
        "note",
        cl.s("engineVersion"),
        "origin",
        x.origin(cfg),
        "secure",
        cfg.secure(),
        "migration",
        db.need(
                "select version from flyway_schema_history where success=1 order by installed_rank"
                    + " desc limit 1")
            .s("version"),
        "status",
        x.http.getHeader("Host"),
        "ready",
        poll.ready);
  }

  J activity(Request x) {
    String id = x.p.s("taskId");
    valid(id.matches("[0-9]{0,18}"));
    return j(
        "items",
        db.rows(
            "select t.id taskId,t.task_kind kind,t.state_code state,t.current_seq"
                + " sequence,s.node_id nodeId,s.action_code action,s.state_code"
                + " status,t.lease_until until,t.failure_code reason,t.last_event_no"
                + " count,g.guard_state lease,t.started_at startedAt,t.preflight_id target from"
                + " op_task t left join op_step s on t.id=s.task_id and s.seq_no=t.current_seq left"
                + " join cluster_guard g on g.cluster_id=t.cluster_id and g.task_id=t.id where"
                + " t.cluster_id=? and (if(?='',t.ended_at is null,t.id=?)) order by t.id"
                + " desc,s.attempt_no desc limit 100",
            x.c,
            id,
            id));
  }

  J traces(Request x) {
    x.require("audit.view");
    String id = x.p.s("taskId");
    valid(id.matches("[1-9][0-9]{0,17}"));
    J task = db.need("select preflight_id pid from op_task where cluster_id=? and id=?", x.c, id);
    return j(
        "items",
        db.rows(
            "select happened_at 'at',actor_name actor,action_code action,target_key target,outcome"
                + " status,request_id code from audit_record where cluster_id=? and (? or"
                + " actor_id=?) and (target_key regexp ? or"
                + " json_unquote(json_extract(detail_json,'$.taskId'))=? or"
                + " json_unquote(json_extract(detail_json,'$.preflightId'))=?) order by id desc"
                + " limit 200",
            x.c,
            x.can("audit.all"),
            x.uid(),
            "/tasks/" + id + "(/|$)",
            id,
            task.s("pid")));
  }

  J silence(Request x) {
    String c = x.c;
    if (x.write) db.need("select id from sr_cluster where id=? for update", c);
    J a = db.doc(c, "silence");
    if (x.write) {
      version(a.n("revision") == x.b.n("revision"));
      long f = x.b.n("from"), t = x.b.n("to");
      valid(f == 0 && t == 0 || f > 0 && t > now() && t > f && t - f <= 604800000);
      a =
          db.save(
              c,
              "silence",
              x.b.copy().with("revision", a.n("revision") + 1, "author", x.user.s("username")));
    }
    return a.with(
        "revision", a.n("revision"), "enabled", a.n("from") <= now() && now() < a.n("to"));
  }

  J checks(Request x) {
    String c = x.c;
    if (x.write) db.need("select id from sr_cluster where id=? for update", c);
    J a = db.doc(c, "schedule"), b = x.b, active = db.doc(c, "customCheck"), draft = a.obj("draft");
    if (x.write) {
      version(a.n("revision") == b.n("revision"));
      switch (b.s("action")) {
        case "schedule" -> {
          valid(b.containsKey("enabled") && b.n("minutes") >= 1 && b.n("minutes") <= 43200);
          a.with(
              "enabled",
              b.b("enabled"),
              "minutes",
              b.n("minutes"),
              "nextAt",
              b.b("enabled") ? iso(now() + b.n("minutes") * 60000) : null);
        }
        case "preview", "submit" -> {
          draft =
              b.only("key threshold")
                  .with(
                      "version",
                      active.n("version") + 1,
                      "author",
                      x.user.s("username"),
                      "uid",
                      x.uid());
          var out = gov.customItems(c, draft);
          if (b.s("action").equals("preview"))
            return j(
                "items",
                out.stream()
                    .map(r -> r.only("name status key").with("note", r.s("observation")))
                    .toList());
          a.with("draft", draft);
        }
        case "approve" -> {
          x.require("ADMIN");
          check(!draft.isEmpty() && !x.uid().equals(draft.s("uid")), 409, "需另一位管理员审批已提交模板");
          active =
              db.save(
                  c,
                  "customCheck",
                  draft.copy().with("enabled", true, "approver", x.user.s("username")));
          draft = j();
          a.remove("draft");
        }
        case "disable" -> {
          x.require("ADMIN");
          active = db.save(c, "customCheck", active.with("enabled", false));
          a.remove("draft");
          draft = j();
        }
        default -> throw fail(400, "未知操作");
      }
      a = db.save(c, "schedule", a.with("revision", a.n("revision") + 1));
    }
    var r =
        a.only("enabled minutes nextAt lastAttemptAt message")
            .with(
                "revision",
                a.n("revision"),
                "approved",
                active.b("enabled"),
                "status",
                draft.isEmpty() ? "" : "待审批",
                "author",
                draft.s("author"),
                "key",
                draft.s("key", active.s("key")),
                "threshold",
                draft.n("threshold", active.n("threshold")),
                "version",
                active.s("version", "0"),
                "note",
                active.s("key") + " " + active.s("threshold") + " " + active.s("approver"));
    r.with(
        "items",
        db.rows(
            "select id,started_at lastAttemptAt,finished_at lastSuccessAt,state_code"
                + " status,if(started_by is null,'定时','手动') source from inspection_run where"
                + " cluster_id=? order by id desc limit 1",
            c));
    return r;
  }

  @Scheduled(fixedDelay = 10000, initialDelay = 10000)
  void tick() {
    if (cfg.cli() || !poll.ready) return;
    for (J row :
        db.rows(
            "select cluster_id id from platform_document d join sr_cluster c on c.id=d.cluster_id"
                + " where c.enabled=1 and doc_key='schedule'")) {
      String c = row.s("id");
      boolean due =
          db.atomic(
              () -> {
                db.need("select id from sr_cluster where id=? for update", c);
                J s = db.doc(c, "schedule");
                if (!s.b("enabled") || ms(s.s("nextAt")) > now()) return false;
                db.save(
                    c,
                    "schedule",
                    s.with(
                        "lastAttemptAt",
                        time(),
                        "nextAt",
                        iso(now() + s.n("minutes") * 60000),
                        "message",
                        "执行中"));
                return true;
              });
      if (!due) continue;
      String result;
      try {
        result = "成功 #" + db.atomic(() -> gov.inspect(c, null)).s("id");
      } catch (Exception e) {
        result = "本次失败，请检查采集和并发任务，下次自动重试";
      }
      String msg = result;
      db.atomic(
          () -> {
            db.need("select id from sr_cluster where id=? for update", c);
            return db.save(c, "schedule", db.doc(c, "schedule").with("message", msg));
          });
    }
  }

  static String logTime(J row, ZoneId zone) {
    if (!row.s("at").isEmpty()) return row.s("at");
    Matcher m =
        Pattern.compile("^(\\d{4}-\\d{2}-\\d{2}|[IWEF]\\d{4})[ T](\\d\\d:\\d\\d:\\d\\d)")
            .matcher(row.s("message"));
    if (!m.find()) return "";
    String d = m.group(1);
    if (d.length() == 5) {
      LocalDate today = LocalDate.now(zone);
      String suffix = "-" + d.substring(1, 3) + "-" + d.substring(3);
      d = today.getYear() + suffix;
      if (d.compareTo(today.plusDays(1).toString()) > 0) d = (today.getYear() - 1) + suffix;
    }
    return instant(d + " " + m.group(2), zone);
  }

  J logs(Request x) {
    var ids = new LinkedHashSet<>(List.of(x.p.s("nodes").split(",")));
    valid(ids.size() <= 6 && x.to() > x.from() && x.to() - x.from() <= 32L * 86400000);
    int ctx = (int) x.p.n("context");
    valid(ctx >= 0 && ctx <= 5);
    var items = new ArrayList<J>();
    var summaries = new ArrayList<J>();
    List<String> w = new ArrayList<>();
    boolean head = x.p.s("side").equals("head");
    ZoneId zone = ZoneId.of(cluster.get(x.c).s("timezone"));
    for (String id : ids) {
      J n = monitor.node(x.c, id), meta = j("nodeId", id, "name", n.s("name"));
      try {
        var rows = hosts.logs(x.c, n, x.p.s("source", "INFO"), head, meta);
        Set<Integer> show = new TreeSet<>(), hits = new HashSet<>();
        for (int i = 0; i < rows.size(); i++) {
          J row = rows.get(i);
          String stamp = logTime(row, zone);
          row.with("at", stamp);
          if (stamp == null || stamp.isBlank() || ms(stamp) < x.from() || ms(stamp) >= x.to())
            continue;
          if (x.eq(row, "level")
              && row.s("message").toLowerCase().contains(x.p.s("keyword").toLowerCase())) {
            hits.add(i);
            for (int k = Math.max(0, i - ctx); k <= Math.min(rows.size() - 1, i + ctx); k++)
              show.add(k);
          }
        }
        for (int i : show) {
          if (items.size() >= 1000) {
            w.add("达到 1000 行上限");
            break;
          }
          var r = rows.get(i);
          if (r.s("at").isBlank() || ms(r.s("at")) < x.from() || ms(r.s("at")) >= x.to()) continue;
          items.add(
              r.only("at level message")
                  .with(
                      "nodeId",
                      id,
                      "name",
                      n.s("name"),
                      "sequence",
                      i + 1,
                      "type",
                      hits.contains(i) ? "命中" : "上下文"));
        }
        summaries.add(meta.with("count", hits.size()));
      } catch (Exception e) {
        w.add(
            n.s("name") + " · " + (e instanceof Fault ? e.getMessage() : "检查 SSH 指纹、路径、时间格式和读取权限"));
      }
    }
    return j(
        "nodes",
        summaries,
        "items",
        items,
        "warnings",
        w,
        "partial",
        !w.isEmpty() || summaries.stream().anyMatch(n -> n.s("status").equals("已截断")),
        "message",
        "每节点最多 256 KiB，按集群时区解析。无年份的 BE 日志按最近一年推断，缺时间行不参与匹配。");
  }
}

package com.starops;

import static com.starops.J.*;

import jakarta.servlet.http.*;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import java.util.stream.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.*;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
class Api {
  @Autowired Desk desk;
  @Autowired Metadata metadata;
  @Autowired Sources sources;
  @Autowired Fleet fleet;
  @Autowired Contract contract;
  @Autowired Auth auth;
  @Autowired Db db;
  @Autowired Settings cfg;
  @Autowired Cluster registry;
  @Autowired Monitor monitor;
  @Autowired Queries queries;
  @Autowired Governance governance;
  @Autowired Operations ops;
  @Autowired Hosts hosts;
  @Autowired PollScheduler collectors;

  @RequestMapping("/api/v1/**")
  ResponseEntity<?> service(HttpServletRequest h, HttpServletResponse res) {
    Request x = new Request(h, res);
    res.setHeader("Cache-Control", "no-store");
    res.setHeader("X-Request-ID", x.req);
    res.setHeader("X-Content-Type-Options", "nosniff");
    try {
      contract.resolve(x);
      check(collectors.ready, 503, "数据库初始化中，请稍后");
      if (x.write) {
        String origin = h.getHeader("Origin"), allowed = x.origin(cfg);
        check(allowed.equals(origin), 403, "请从平台同源页面提交");
      }
      if (!x.op.startsWith("getAuth") && !x.op.startsWith("postAuthLogin")) authorize(x, false);
      contract.read(x);
      if (x.op.endsWith("Probe")) {
        auth.actor(x.http, true);
        J cluster = registry.get(x.c);
        if (!cluster.b("webMonitor")) cfg.requireApproved(Cluster.seeds(cluster));
        check(cfg.mock() || cluster.b("hasMonitor"), 422, "请先在集群接入中连接数据库");
        collectors.collect(x.c, true, true);
      }
      Object data;
      boolean removing = x.op.equals("deleteClustersCid");
      if (removing) collectors.reserve(x.c, true);
      try {
        data = x.write ? db.atomic(() -> execute(x)) : execute(x);
      } finally {
        if (removing) collectors.active.remove(x.c);
      }
      if (removing || x.op.equals("putClustersCidSources")) {
        collectors.due.remove(x.c);
        collectors.due.remove("sql" + x.c);
      }
      if ((x.b.containsKey("connection") || x.b.b("reuseConnection"))
          && in(x.op, "postClusters", "putClustersCid")
          && data instanceof J updated) collectors.due.remove(updated.s("id"));
      if (data instanceof String s)
        return ResponseEntity.status(x.status)
            .contentType(
                MediaType.parseMediaType(
                    x.op.endsWith("Events")
                        ? "text/event-stream;charset=UTF-8"
                        : "text/csv;charset=UTF-8"))
            .body(s);
      return ResponseEntity.status(x.status).body(data);
    } catch (Exception e) {
      Fault f =
          e instanceof Fault problem
              ? problem
              : e instanceof IllegalArgumentException
                      || e instanceof DateTimeException
                      || e instanceof IndexOutOfBoundsException
                  ? fail(400, "参数格式错误")
                  : e instanceof DuplicateKeyException || e instanceof ConcurrencyFailureException
                      ? fail(409, "记录已存在或发生并发冲突")
                      : e instanceof DataIntegrityViolationException
                          ? fail(400, "数据不符合约束")
                          : fail(503, "服务暂不可用，请检查管理库和采集状态");
      if (f.code >= 500)
        System.err.println(
            x.req
                + " "
                + x.op
                + " "
                + e.getClass().getSimpleName()
                + " "
                + Arrays.stream(e.getStackTrace())
                    .filter(s -> s.getClassName().startsWith("com.starops"))
                    .findFirst()
                    .orElse(null));
      try {
        if (x.write || in("" + f.code, "403", "404")) audit(x, "REJECT_" + f.code);
      } catch (Exception ignored) {
      }
      return ResponseEntity.status(f.code)
          .body(
              j(
                  "code",
                  "E" + f.code,
                  "message",
                  f.getMessage(),
                  "requestId",
                  x.req,
                  "retryable",
                  f.code >= 500));
    }
  }

  void authorize(Request x, boolean lock) {
    x.user = auth.actor(x.http, lock);
    check(
        !x.user.b("mustChange") || in(x.op, "getMe", "postAuthLogout", "postAuthPassword"),
        403,
        "请先修改初始密码");
    if (!x.c.isEmpty()) {
      x.grant = auth.grant(x.user, x.c);
      check(
          !x.grant.strings("actions").isEmpty()
              && db.count("select count(*) from sr_cluster where id=? and enabled=1", x.c) == 1,
          404,
          "集群不可见");
    }
    for (String a : x.route.s("x-permission").split("\\+"))
      if (!in(a, "DYNAMIC", "SESSION")) x.require(a);
  }

  void audit(Request x, String result) {
    db.audit(
        x.c,
        x.user,
        x.req,
        x.op,
        x.detail.containsKey("connectionId") && in(x.op, "postDeskStopQuery", "postDeskDisconnect")
            ? "FE " + x.detail.s("fe") + " · 连接 " + x.detail.s("connectionId")
            : x.op.isEmpty() ? "-" : x.path,
        result,
        x.detail.with("mode", cfg.mode()));
  }

  Object execute(Request x) {
    if (x.op.equals("getAuthCsrf")) return auth.csrf(x.res);
    if (x.op.equals("postAuthLogin")) {
      J session = auth.login(x.http, x.res, x.b);
      x.user = session.obj("user");
      audit(x, "OK");
      return contract.project(x, session);
    }
    if (x.write) authorize(x, true);
    String scope = hex(x.path + x.op + x.user.n("version"));
    var fingerprintBody = new TreeMap<>(x.b);
    fingerprintBody.remove("initialPassword");
    if (x.b.containsKey("connection"))
      fingerprintBody.put("connection", x.b.obj("connection").copy().with("password", null));
    if (x.b.containsKey("hostAccess"))
      fingerprintBody.put("hostAccess", x.b.obj("hostAccess").copy().with("secret", null));
    if (x.op.contains("Sources") && x.b.containsKey("hosts"))
      fingerprintBody.put(
          "hosts", x.b.list("hosts").stream().map(h -> h.copy().with("secret", null)).toList());
    byte[] fingerprint = hash(json(fingerprintBody));
    boolean idem =
        x.write
            && !x.op.startsWith("postAuth")
            && !x.op.endsWith("Reveal")
            && !x.op.contains("Export");
    if (idem) {
      J old =
          db.one(
              "select request_hash,result_ref from api_idempotency where actor_id=? and scope_key=?"
                  + " and idem_key=? for update",
              x.uid(),
              scope,
              x.key);
      if (old != null) {
        version(MessageDigest.isEqual((byte[]) old.get("request_hash"), fingerprint));
        String r = old.s("result_ref");
        if (r.startsWith("fleet/")) return contract.project(x, fleet.job(r.substring(6)));
        if (r.startsWith("task/")) return contract.project(x, ops.task(x, r.substring(5)));
        if (r.startsWith("report/")) return contract.project(x, ops.report(x, r.substring(7)));
        throw fail(409, "此请求已处理，请刷新");
      }
    }
    Object value;
    Thread thread = Thread.currentThread();
    String previous = thread.getName();
    boolean collecting =
        in(x.op, "postClustersCidSourcesCheck", "postDeskDiscovery")
            || (x.b.containsKey("connection") || x.b.b("reuseConnection"))
                && in(x.op, "postClusters", "putClustersCid");
    try {
      if (collecting) thread.setName(SqlSource.NAME);
      value = contract.project(x, dispatch(x));
    } finally {
      if (collecting) thread.setName(previous);
    }
    if (value instanceof J result) {
      if (x.op.endsWith("Preflights")) x.detail.with("preflightId", result.s("preflightId"));
      if (x.op.endsWith("Tasks") && x.write) x.detail.with("taskId", result.s("id"));
    }
    if (idem) {
      String ref =
          value instanceof J a
              ? (x.op.contains("Fleet")
                  ? "fleet/" + a.s("id")
                  : x.op.endsWith("Preflights")
                      ? "report/" + a.s("preflightId")
                      : x.op.endsWith("Tasks") || x.op.endsWith("Control")
                          ? "task/" + a.s("id")
                          : a.s("id"))
              : "";
      db.run(
          "insert into api_idempotency values(?,?,?,?,?,'DONE',now(3)+interval 1 day)",
          x.uid(),
          scope,
          x.key,
          fingerprint,
          ref);
    }
    if (x.write
        || x.op.endsWith("Logs")
        || x.op.contains("Desk")
            && (x.op.endsWith("Business")
                || x.op.endsWith("Identity")
                || x.op.endsWith("Sessions")
                || x.op.endsWith("Logs")))
      audit(x, value instanceof J a && a.s("verdict").equals("BLOCK") ? "BLOCK" : "OK");
    return value;
  }

  Object dispatch(Request x) {
    String op = x.op.replace("ClustersCid", "");
    if (op.contains("Sources")) return sources.handle(x, op);
    if (op.contains("Metadata")) return metadata.handle(x, op);
    if (op.contains("Fleet")) return fleet.handle(x, op);
    if (op.contains("Desk")) return desk.handle(x, op);
    if (op.equals("getMe")) return auth.session(x.user, auth.cookie(x.http, "STAROPS_CSRF"));
    if (op.equals("postAuthLogout")) {
      auth.logout(x.http, x.res);
      return x.receipt();
    }
    if (op.equals("postAuthPassword")) {
      String h =
          db.need("select password_hash from app_user where id=?", x.uid()).s("password_hash");
      check(
          auth.encoder.matches(x.b.s("oldPassword"), h)
              && !x.b.s("oldPassword").equals(x.b.s("newPassword")),
          400,
          "当前密码不正确或新密码未变化");
      auth.reset(x.uid(), auth.encode(x.b.s("newPassword")), false);
      auth.logout(x.http, x.res);
      return x.receipt();
    }
    if (op.contains("Users")) return auth.users(x);
    if (op.equals("postExports")) return export(x);
    if (op.matches(".*(Ssh|NidLogs|Approve).*")) return hosts.handle(x, op);
    if (op.matches(".*(Tasks|Preflights|MaintenanceWindows).*")) return ops.handle(x, op);
    if (op.matches(".*(Queries|Templates|Analysis|Compare|Loads|Mvs).*"))
      return queries.handle(x, op);
    if (op.matches(".*(Overview|Metrics|Storage|Nodes|Nav).*")) return monitor.handle(x, op);
    if (op.matches(".*(Audit|Dingtalk|Deliveries|Alerts|Rules|Inspections).*"))
      return governance.handle(x, op);
    return registry.handle(x, op);
  }

  String export(Request x) {
    String d = x.b.s("domain");
    x.require(Auth.perms.obj("export").s(d));
    x.p = x.b.obj("filters");
    if (x.p.containsKey("from")) valid(x.to() > x.from() && x.to() - x.from() <= 32L * 86400000);
    x.detail.with("domain", d);
    if (x.p.containsKey("snapshot")) {
      Request.Snapshot snap = x.checked(x.p.s("snapshot"));
      String path = snap.route().substring(("/clusters/" + x.c + "/").length());
      String columns =
          switch (d) {
            case "NODE" ->
                path.equals("nodes")
                    ? "id name host kind displayAddress role state cpuPct memPct diskPct warnings"
                        + " observedAt"
                    : "";
            case "AUDIT" ->
                path.equals("audit") ? "id at actor action target mode outcome requestId" : "";
            case "STORAGE" ->
                path.equals("storage")
                    ? "id database name dataBytes replicaBytes tabletCount partitionCount rows"
                        + " replicaCount"
                    : "";
            case "SQL" ->
                path.equals("templates")
                    ? "id digest maskedSql executions meanMs p95Ms maxMs sumMs"
                    : in(path, "queries", "queries/live")
                        ? "id queryId sqlClass startedAt account database durationMs elapsedMs"
                            + " lastSeen feNodeId connectionId resourceGroup observedRows"
                            + " memoryBytes spillBytes liveCpuMs state maskedSql scanBytes"
                        : "";
            default -> "";
          };
      valid(!columns.isEmpty());
      check(snap.rows().size() <= 10000, 422, "最多导出一万条，请缩小范围");
      var rows = snap.rows() instanceof QueryIndex ? queries.details(x, snap.rows()) : snap.rows();
      return csv(rows.stream().map(r -> r.only(columns)).toList());
    }
    List<J> rows =
        switch (d) {
          case "AUDIT" -> governance.audit(x);
          case "INSPECTION" -> governance.inspection(x, x.p.s("inspectionId")).list("items");
          case "NODE" ->
              monitor.nodes(x).stream()
                  .map(
                      r ->
                          r.only(
                              "id name host kind role state cpuPct memPct diskPct warnings"
                                  + " observedAt"))
                  .toList();
          case "STORAGE" ->
              monitor.tables(x).stream()
                  .map(
                      r ->
                          r.only(
                              "id database name dataBytes replicaBytes tabletCount partitionCount"
                                  + " rows replicaCount"))
                  .toList();
          case "SQL" ->
              x.p.s("view").equals("TEMPLATES")
                  ? queries.templates(queries.filtered(x, false)).stream()
                      .map(r -> r.only("id digest maskedSql executions meanMs p95Ms maxMs sumMs"))
                      .toList()
                  : queries.filtered(x, x.p.s("view").equals("LIVE")).stream()
                      .map(
                          r ->
                              r.only(
                                  "id queryId sqlClass startedAt account database durationMs"
                                      + " elapsedMs lastSeen feNodeId connectionId resourceGroup"
                                      + " observedRows memoryBytes spillBytes liveCpuMs state"
                                      + " maskedSql scanBytes"))
                      .toList();
          default -> monitor.export(x, d);
        };
    check(rows.size() <= 10000, 422, "最多导出一万条，请缩小范围");
    return csv(rows);
  }

  static String csv(List<J> rows) {
    Set<String> keys = new LinkedHashSet<>();
    rows.forEach(r -> keys.addAll(r.keySet()));
    StringBuilder out = new StringBuilder("\uFEFF" + String.join(",", keys) + "\r\n");
    for (J r : rows)
      out.append(
              keys.stream()
                  .map(
                      k -> {
                        String s = r.s(k).replace("\"", "\"\"").replaceAll("[\\p{Cntrl}]", " ");
                        return "\"" + (s.stripLeading().matches("^[=+@-].*") ? "'" : "") + s + "\"";
                      })
                  .collect(Collectors.joining(",")))
          .append("\r\n");
    return out.toString();
  }
}

package com.starops;

import static com.starops.J.*;

import java.time.*;
import java.util.*;
import java.util.stream.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
class Governance {
  @Autowired Db db;
  @Autowired Settings cfg;
  @Autowired Cluster cluster;
  @Autowired Notifications notify;
  @Autowired org.springframework.context.ApplicationEventPublisher publisher;

  List<J> rules(String c) {
    return db
        .rows(
            "select id,rule_key 'key',title,rule_json r from alert_rule where cluster_id=? order by"
                + " id",
            c)
        .stream()
        .map(r -> r.with("rule", r.obj("r")))
        .toList();
  }

  J limits(String c) {
    J l = j();
    for (J r : rules(c)) if (!custom(r)) l.put(r.s("key"), r.obj("rule").get("threshold"));
    return l;
  }

  J thresholds(String c) {
    J sample = db.doc(c, "alert.samples");
    boolean fresh = now() - sample.n("at") <= db.doc(c, "health").n("interval", 15) * 2500L;
    return j(
        "rules",
        rules(c),
        "cpuPct",
        fresh ? sample.get("cpu_pct") : null,
        "memPct",
        fresh ? sample.get("mem_pct") : null,
        "version",
        db.count("select threshold_version from sr_cluster where id=?", c));
  }

  // The storage key isolates timers. Multiple rules can evaluate the same expression.
  static String expression(J row) {
    return row.obj("rule").s("expressionKey", row.s("key"));
  }

  static boolean custom(J row) {
    return row.s("key").startsWith("custom-");
  }

  static void validateRule(String key, J rule) {
    valid(
        key.equals(rule.s("expressionKey"))
            && rule.num("threshold") >= 1
            && rule.num("threshold") <= EngineMetrics.maximum(key)
            && rule.n("durationSec") <= 86400
            && rule.n("recoverySec") <= 86400
            && rule.n("durationSec") >= 0
            && rule.n("recoverySec") >= 0
            && in(rule.s("severity"), "CRITICAL", "WARNING"));
    if (AlertSignals.instant(key)) {
      valid(rule.n("durationSec") == 0 && rule.n("recoverySec") == 0);
      if (AlertSignals.stateRule(key)) valid(rule.num("threshold") == 1);
    }
  }

  static String ruleTitle(String title, List<J> rows, String except) {
    String name = title.strip();
    check(
        !name.isBlank() && name.length() <= 64 && name.chars().noneMatch(Character::isISOControl),
        400,
        "请填写 1 至 64 个字符的规则名称");
    check(
        rows.stream()
            .noneMatch(r -> !r.s("id").equals(except) && name.equalsIgnoreCase(r.s("title"))),
        409,
        "当前集群已有同名规则，请修改规则名称");
    return name;
  }

  J changeRules(Request x, String op) {
    String c = x.c;
    J b = x.b;
    J guard = db.need("select threshold_version v from sr_cluster where id=? for update", c);
    List<J> rows = rules(c);
    boolean all = op.equals("putRulesThresholds");
    if (all) version(guard.n("v") == b.n("expectedVersion"));
    J saved = null;
    if (op.equals("postRules")) {
      String metric = b.s("expressionKey");
      check(
          rows.stream().anyMatch(r -> !custom(r) && r.s("key").equals(metric)),
          400,
          "请选择当前集群支持的告警指标");
      String title = ruleTitle(b.s("title"), rows, "");
      String key = "custom-" + UUID.randomUUID();
      J rule = b.copy().with("title", null, "version", 1);
      validateRule(metric, rule);
      db.run(
          "insert into"
              + " alert_rule(cluster_id,rule_key,title,severity,enabled,rule_json,version_no,updated_by,updated_at)"
              + " values(?,?,?,?,?,?,1,?,now(3))",
          c,
          key,
          title,
          rule.s("severity"),
          rule.b("enabled"),
          json(rule),
          x.uid());
      saved = j("id", db.id(), "key", key, "title", title, "rule", rule);
    } else {
      for (J row : rows) {
        if (all && (custom(row) || !b.containsKey(row.s("key")))) continue;
        if (!all && !row.s("id").equals(x.id)) continue;
        J old = row.obj("rule");
        if (!all) version(old.n("version") == b.n("version"));
        if (op.equals("deleteRulesRid")) {
          check(custom(row), 400, "内置规则不能删除");
          check(!old.b("enabled"), 409, "请先停用规则");
          db.run("delete from alert_rule where cluster_id=? and id=?", c, row.s("id"));
          db.run(
              "delete from platform_document where cluster_id=? and doc_key like ?",
              c,
              "eval.%." + row.s("key"));
          saved = x.receipt();
          break;
        }
        J rule =
            all ? old.copy().with("threshold", b.get(row.s("key"))) : b.copy().with("title", null);
        validateRule(expression(row), rule);
        String title = row.s("title");
        if (!all && b.containsKey("title")) {
          check(custom(row), 400, "内置规则名称不可修改");
          title = ruleTitle(b.s("title"), rows, x.id);
        }
        rule.with("version", old.n("version") + 1);
        db.run(
            "update alert_rule set"
                + " version_no=version_no+1,rule_json=?,severity=?,enabled=?,title=?,updated_at=now(3),updated_by=?"
                + " where id=?",
            json(rule),
            rule.s("severity"),
            rule.b("enabled"),
            title,
            x.uid(),
            row.s("id"));
        if (!rule.b("enabled") && old.b("enabled"))
          for (J incident :
              db.rows(
                  "select id,version_no version from alert_incident where cluster_id=? and"
                      + " rule_id=? and active_key is not null for update",
                  c,
                  row.s("id")))
            transition(c, incident.s("id"), "CLOSE", "规则已停用", x.uid(), incident.n("version"));
        saved = row.with("title", title, "rule", rule);
      }
    }
    found(saved);
    db.run("update sr_cluster set threshold_version=threshold_version+1 where id=?", c);
    return all ? thresholds(c) : saved;
  }

  static final String incidentsSql =
      "select id,rule_id rid,object_key object,severity,state_code state,title,evidence_json"
          + " evidence,first_at firstAt,last_at lastAt,version_no version,trigger_rule_version"
          + " triggerRuleVersion from alert_incident where cluster_id=?";

  J incident(String c, String id) {
    J r = db.need(incidentsSql + " and id=?", c, id);
    return r.merge(r.obj("evidence"))
        .with(
            "history",
            db.rows(
                "select coalesce(u.login_name,'系统') actor,happened_at 'at',event_kind"
                    + " action,reason_masked reason from alert_event a left join app_user u on"
                    + " a.actor_id=u.id where a.cluster_id=? and incident_id=? order by a.id",
                c,
                id));
  }

  List<J> incidents(Request x) {
    return db.rows(incidentsSql + " order by last_at desc limit 5000", x.c).stream()
        .filter(r -> x.eq(r, "state") && x.matches(r.only("title object severity")))
        .map(r -> r.merge(r.obj("evidence")).with("history", List.of()))
        .toList();
  }

  void transition(String c, String id, String action, String reason, String uid, long version) {
    J old = db.need(incidentsSql + " and id=? for update", c, id);
    version(old.n("version") == version);
    String state = old.s("state");
    String next =
        switch (action) {
          case "ACK" -> {
            version(state.equals("OPEN"));
            yield "ACKED";
          }
          case "CLOSE" -> {
            version(in(state, "ACKED", "OPEN"));
            valid(!reason.isBlank() && reason.length() <= 240);
            yield "CLOSED";
          }
          case "REOPEN" -> {
            version(state.equals("CLOSED"));
            yield "OPEN";
          }
          default -> throw fail(400, "无此操作");
        };
    String key = old.obj("evidence").s("ruleKey");
    boolean recovery = uid == null && action.equals("CLOSE");
    if (recovery) reason = AlertSignals.recovered(key) + " · " + reason;
    byte[] activeKey = hash(old.s("rid") + ":" + old.s("object"));
    db.run(
        "update alert_incident set"
            + " active_key=?,state_code=?,closed_at=if(?='CLOSED',now(3),null),version_no=version_no+1,last_at=now(3)"
            + " where id=?",
        next.equals("CLOSED") ? null : activeKey,
        next,
        next,
        id);
    db.run(
        "insert into alert_event values(null,?,?,?,?,?,now(3))", c, id, action, uid, safe(reason));

    if (recovery || action.equals("REOPEN")) {
      String message =
          recovery
              ? (AlertSignals.stateRule(key) ? "" : old.s("title").replace(" 达到阈值", "") + " · ")
                  + reason
              : "重新打开 · " + old.s("title");
      signal(
          c,
          id,
          key,
          id + "-" + version,
          recovery ? "RECOVERY" : old.s("severity"),
          old.s("object"),
          message);
    } else publisher.publishEvent(new AlertChange(c, id, "", "", null));
  }

  void signal(
      String c,
      String id,
      String key,
      String source,
      String severity,
      String object,
      String description) {
    String topic = AlertSignals.stateRule(key) ? "NODE" : "RESOURCE";
    String message =
        cluster.get(c).s("name")
            + " · "
            + (object.equals("集群") ? "" : object + " · ")
            + description;
    String outbox = notify.enqueue(c, topic, source, severity, message, false);
    publisher.publishEvent(new AlertChange(c, id, severity, message, outbox));
  }

  void open(String c, J rule, String obj, double val) {
    open(c, rule, obj, val, "");
  }

  String open(String c, J rule, String obj, double val, String detail) {
    J r = rule.obj("rule");
    String key = expression(rule);
    boolean down = key.endsWith("_down") || AlertSignals.stateRule(key);
    String title = rule.s("title") + (down ? "" : " 达到阈值");
    String unit =
        down
            ? "状态"
            : EngineMetrics.specs.containsKey(key)
                ? Metrics.unit(key)
                : key.endsWith("Ms") ? "ms" : "%";
    String reason =
        detail.isBlank()
            ? (down
                ? title
                : String.format(Locale.ROOT, "%.2f%s ≥ %s%s", val, unit, r.s("threshold"), unit))
            : detail;
    J evidence =
        j(
            "ruleKey",
            key,
            "reason",
            reason,
            "advice",
            down ? "请核查节点心跳、采集地址、网络和监控账号权限" : "核查资源使用和近期负载，确认是否持续异常",
            "triggerEvidence",
            List.of(j("key", key, "value", val, "unit", unit, "quality", "OK")));
    db.run(
        "insert into alert_incident values(null,?,?,?,?,?,'OPEN',?,?,now(3),now(3),null,1,?)",
        c,
        rule.s("id"),
        obj,
        hash(rule.s("id") + ":" + obj),
        r.s("severity"),
        title,
        json(evidence),
        r.n("version"));
    String id = db.id();
    db.run(
        "insert into alert_event values(null,?,?,'OPEN',null,?,now(3))",
        c,
        id,
        evidence.s("reason"));
    signal(
        c,
        id,
        key,
        id,
        r.s("severity"),
        obj,
        title.equals(reason) ? title : title + " · " + reason);
    return id;
  }

  void evaluate(String c) {
    evaluate(c, Map.of());
  }

  void evaluate(String c, Map<String, J> readings) {
    db.atomic(
        () -> {
          List<J> nodes =
              db.rows(
                  "select id,node_kind kind,alive_state status,facts_json facts from sr_node where"
                      + " cluster_id=? and retired_at is null",
                  c);
          for (J n : nodes) {
            J facts = n.obj("facts");
            if (!n.s("status").equals("ONLINE")) facts = facts.only("name");
            n.with("facts", facts.merge(readings.getOrDefault(n.s("id"), j())));
          }
          long at = now() / 15000 * 15000;
          String fe =
              Metrics.singleFe(nodes.stream().filter(n -> n.s("kind").equals("FE")).toList());
          var windows = Latency.read(db, c, at - 15000, at, 15000);
          Object p95 =
              windows.isEmpty()
                  ? readings.getOrDefault(fe, j()).get("fe_p95_ms")
                  : windows.getLast().b("bad") ? null : windows.getLast().get("latency_p95_ms");
          if (p95 != null)
            nodes.add(j("id", "cluster", "facts", j("name", "集群", "latencyP95Ms", p95)));
          for (J rule : rules(c)) {
            J r = rule.obj("rule");
            if (!r.b("enabled")) continue;
            String key = expression(rule);
            if (key.equals("topology_down")
                || AlertSignals.instant(key)
                || in(key, "cpuPct", "memPct")) continue;
            for (J n : nodes) {
              if (!cfg.mock()
                  && EngineMetrics.specs.containsKey(key)
                  && !EngineMetrics.specs.get(key).s("kind").equals(n.s("kind"))) continue;
              String k = expression(rule), id = n.s("id"), obj = n.obj("facts").s("name");
              if (!n.obj("facts").containsKey(k)) {
                db.run(
                    "delete from platform_document where cluster_id=? and doc_key=?",
                    c,
                    "eval." + id + "." + rule.s("key"));
                continue;
              }
              double val = n.obj("facts").num(k);
              evaluateValue(c, rule, id, obj, val);
            }
          }
          return null;
        });
  }

  void resources(String c, J values) {
    db.atomic(
        () -> {
          db.save(c, "alert.samples", values.copy().with("at", now()));
          for (J rule : rules(c)) {
            String key = expression(rule);
            if (!rule.obj("rule").b("enabled") || !AlertSignals.aggregate(key)) continue;
            String source = key.equals("clusterCpuPct") ? "cpu_pct" : "mem_pct";
            if (values.containsKey(source) && Double.isFinite(values.num(source)))
              evaluateValue(c, rule, "cluster", "集群", values.num(source));
          }
          return null;
        });
  }

  void offline(String c, String error) {
    db.atomic(
        () -> {
          for (J rule : rules(c))
            if (expression(rule).equals("clusterOffline") && rule.obj("rule").b("enabled"))
              evaluateValue(
                  c,
                  rule,
                  "cluster",
                  "集群",
                  1,
                  "DENIED".equals(error) ? "监控账号无法读取拓扑，平台判定离线" : "所有 FE 入口均未能返回集群拓扑");
          return null;
        });
  }

  void topology(String c, List<J> nodes) {
    db.atomic(
        () -> {
          long alive = nodes.stream().filter(n -> n.b("alive")).count();
          String health = "在线节点 " + alive + " / " + nodes.size();
          for (J rule : rules(c)) {
            if (!rule.obj("rule").b("enabled")) continue;
            String key = expression(rule);
            switch (key) {
              case "clusterOffline" ->
                  evaluateValue(c, rule, "cluster", "集群", alive == 0 ? 1 : 0, health);
              case "clusterPartial" -> {
                if (alive > 0)
                  evaluateValue(c, rule, "cluster", "集群", alive < nodes.size() ? 1 : 0, health);
              }
              case "nodeOffline", "cpuPct", "memPct" -> {
                for (J n : nodes) {
                  String id = n.s("id");
                  if (key.equals("nodeOffline")) {
                    evaluateValue(
                        c,
                        rule,
                        id,
                        n.s("kind") + " #" + id,
                        n.b("alive") ? 0 : 1,
                        n.s("displayAddress", n.s("host")) + (n.b("alive") ? " 已上线" : " 心跳离线"));
                  } else if (n.b("alive") && n.containsKey(key) && Double.isFinite(n.num(key))) {
                    evaluateValue(c, rule, id, n.s("name"), n.num(key));
                  } else
                    db.run(
                        "delete from platform_document where cluster_id=? and doc_key=?",
                        c,
                        "eval." + id + "." + rule.s("key"));
                }
              }
            }
          }
          return null;
        });
  }

  void availability(String c, boolean healthy, long interval, Metrics metrics) {
    db.atomic(
        () -> {
          double value = healthy ? 0 : 1;
          metrics.sample(c, "cluster", "topology_down", value, "", now(), interval);
          for (J rule : rules(c))
            if (expression(rule).equals("topology_down") && rule.obj("rule").b("enabled"))
              evaluateValue(c, rule, "cluster", "集群", value);
          return null;
        });
  }

  void evaluateValue(String c, J rule, String id, String obj, double val) {
    evaluateValue(c, rule, id, obj, val, "");
  }

  void evaluateValue(String c, J rule, String id, String obj, double val, String detail) {
    J r = rule.obj("rule");
    String k = expression(rule);
    String cursor = "eval." + id + "." + rule.s("key");
    J state = db.doc(c, cursor);
    String previous = state.s("incident");
    long now = now();
    boolean high = val >= r.num("threshold");
    boolean low = val < r.num("threshold") * (r.n("recoverySec") == 0 ? 1 : .95);
    String mode = high ? "HIGH" : low ? "LOW" : "HOLD";
    if (!state.s("mode").equals(mode)
        || state.n("version") != r.n("version")
        || (!AlertSignals.instant(k)
            && now - state.n("last") > db.doc(c, "health").n("interval", 15) * 2500))
      state = j("version", r.n("version"), "mode", mode, "since", now);
    state.with("last", now);
    J active =
        db.one(
            "select id,version_no v from alert_incident where cluster_id=? and"
                + " active_key=? for update",
            c,
            hash(rule.s("id") + ":" + obj));
    long elapsed = now - state.n("since");
    if (high && active == null && !state.b("fired") && elapsed >= r.n("durationSec") * 1000)
      state.with("incident", open(c, rule, obj, val, detail));
    if (high && active != null) state.with("incident", active.s("id"));
    // A manual close acknowledges handling. Still report the subsequent observed return online.
    if (low && active == null && !previous.isBlank() && AlertSignals.stateRule(k)) {
      String reason = AlertSignals.recovered(k) + " · " + detail;
      db.run(
          "insert into alert_event values(null,?,?,'RECOVERY',null,?,now(3))",
          c,
          previous,
          safe(reason));
      signal(c, previous, k, previous + "-online", "RECOVERY", obj, reason);
    }
    if (high && (active != null || elapsed >= r.n("durationSec") * 1000)) state.with("fired", true);
    db.save(c, cursor, state);
    if (active != null && low && elapsed >= r.n("recoverySec") * 1000)
      transition(
          c,
          active.s("id"),
          "CLOSE",
          detail.isBlank() ? "已低于恢复阈值，当前值 " + String.format(Locale.ROOT, "%.2f", val) : detail,
          null,
          active.n("v"));
    if (active != null && high)
      db.run("update alert_incident set last_at=now(3) where id=?", active.s("id"));
  }

  J inspection(Request x, String id) {
    J r =
        db.need(
            "select id,started_at startedAt,finished_at finishedAt,started_by is not null"
                + " manual,state_code state,results_json results from inspection_run where"
                + " cluster_id=? and id=?",
            x.c,
            id);
    return r.merge(r.obj("results"));
  }

  J inspect(String c, String uid) {
    db.need("select id from sr_cluster where id=? for update nowait", c);
    check(
        db.count(
                "select count(*) from inspection_run where cluster_id=? and"
                    + " started_at>now(3)-interval 2 second",
                c)
            == 0,
        409,
        "巡检正在运行或刚刚完成");
    var items = new ArrayList<J>();
    J l = limits(c);
    J cl = cluster.get(c);
    items.add(
        item(
            "topology",
            "集群连接",
            cl.s("status").equals("ONLINE") ? "PASS" : "ATTENTION",
            cl.s("status")));
    for (J n : db.rows(Monitor.nodeSelect, c)) {
      J facts = n.obj("facts");
      boolean stale = cl.s("status").equals("OFFLINE");
      items.add(
          item(
              n.s("id"),
              facts.s("name") + " · 存活",
              stale ? "UNKNOWN" : n.b("alive") ? "PASS" : "ATTENTION",
              stale ? "未采集" : n.s("state")));
      for (String key : List.of("cpuPct", "memPct", "diskPct")) {
        boolean ok = !stale && facts.containsKey(key) && n.b("alive");
        items.add(
            item(
                n.s("id") + "." + key,
                facts.s("name") + " · " + key,
                !ok ? "UNKNOWN" : facts.num(key) >= l.num(key) ? "ATTENTION" : "PASS",
                ok ? facts.s(key) + "% / " + l.s(key) + "%" : "缺少来源"));
      }
    }
    J custom = db.doc(c, "customCheck");
    if (custom.b("enabled")) items.addAll(customItems(c, custom));
    for (J cap : cluster.caps(c))
      items.add(
          item(
              cap.s("key"),
              cap.s("target") + " · " + cap.s("key"),
              cap.s("state").equals("SUPPORTED") ? "PASS" : "UNKNOWN",
              cap.s("reasonCode", cap.s("state"))));
    J result =
        j(
            "items",
            items,
            "total",
            items.size(),
            "unknown",
            count(items, "UNKNOWN"),
            "attention",
            count(items, "ATTENTION"),
            "passed",
            count(items, "PASS"));
    db.run(
        "insert into inspection_run values(null,?,?,now(3),now(3),'SUCCEEDED',?)",
        c,
        uid,
        json(result));
    return j("id", db.id());
  }

  List<J> customItems(String c, J spec) {
    String k = spec.s("key");
    valid(
        in(k, "cpuPct", "memPct", "diskPct", "uptimeSec")
            && spec.n("threshold") > 0
            && spec.n("threshold") <= (k.equals("uptimeSec") ? 31536000 : 100));
    boolean offline = cluster.get(c).s("status").equals("OFFLINE");
    return db.rows(Monitor.nodeSelect, c).stream()
        .map(
            n -> {
              J f = n.obj("facts").merge(n);
              boolean ok = !offline && n.b("alive") && f.containsKey(k);
              return item(
                  "custom." + n.s("id"),
                  f.s("name", n.s("host")) + " · " + k + " v" + spec.n("version"),
                  !ok
                      ? "UNKNOWN"
                      : (k.equals("uptimeSec")
                              ? f.num(k) < spec.n("threshold")
                              : f.num(k) >= spec.n("threshold"))
                          ? "ATTENTION"
                          : "PASS",
                  ok ? f.s(k) + " / " + spec.s("threshold") : "无采样");
            })
        .toList();
  }

  long count(List<J> l, String s) {
    return l.stream().filter(r -> r.s("status").equals(s)).count();
  }

  J item(String key, String name, String state, String obs) {
    return j(
        "key",
        key,
        "name",
        name,
        "status",
        state,
        "observation",
        obs,
        "advice",
        state.equals("PASS") ? "无需处理" : state.equals("UNKNOWN") ? "检查来源、权限和采集水位" : "检查节点或相关负载");
  }

  List<J> audit(Request x) {
    return db
        .rows(
            "select id,happened_at 'at',actor_name actor,action_code action,target_key"
                + " target,outcome,request_id requestId,coalesce(detail_json->>'$.mode','LOCAL')"
                + " mode from audit_record where (cluster_id=? or (cluster_id is null and (? or"
                + " actor_id=?))) and (? or actor_id=?) and happened_at>=? and happened_at<? order"
                + " by id desc",
            x.c,
            x.admin(),
            x.uid(),
            x.can("audit.all"),
            x.uid(),
            ts(x.from()),
            ts(x.to()))
        .stream()
        .filter(r -> x.eq(r, "actor") && x.matches(r))
        .toList();
  }

  Object handle(Request x, String op) {
    String c = x.c, id = x.id;
    J b = x.b;
    return switch (op) {
      case "getRules" -> x.page(rules(c));
      case "getRulesThresholds" -> thresholds(c);
      case "postRules", "putRulesThresholds", "putRulesRid", "deleteRulesRid" -> changeRules(x, op);
      case "getAlerts" -> x.page(incidents(x));
      case "getAlertsIid" -> incident(c, id);
      case "postAlertsIidTransition" -> {
        x.require(Auth.perms.obj("transition").s(b.s("action")));
        transition(c, id, b.s("action"), b.s("reason").strip(), x.uid(), b.n("version"));
        yield incident(c, id);
      }
      case "getInspections" ->
          x.page(
              db
                  .rows(
                      "select id,started_by is not null manual from inspection_run where"
                          + " cluster_id=? order by id desc",
                      c)
                  .stream()
                  .filter(r -> !x.p.containsKey("manual") || r.b("manual") == x.p.b("manual"))
                  .map(r -> inspection(x, r.s("id")))
                  .toList());
      case "postInspections" -> inspection(x, inspect(c, x.uid()).s("id"));
      case "getInspectionsIid" -> inspection(x, id);
      case "getAudit" -> x.page(audit(x));
      default -> notify.handle(x, op);
    };
  }
}

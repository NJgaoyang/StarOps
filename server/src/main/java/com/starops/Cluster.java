package com.starops;

import static com.starops.J.*;

import java.time.*;
import java.util.*;
import java.util.stream.*;
import org.springframework.stereotype.Component;

@Component
class Cluster {
  @org.springframework.beans.factory.annotation.Autowired WebMonitor web;
  final Db db;
  final Settings cfg;
  final Auth auth;

  Cluster(Db d, Settings s, Auth a) {
    db = d;
    cfg = s;
    auth = a;
  }

  static final String cols =
      "select id,cluster_key clusterKey,display_name name,environment_code"
          + " environment,deployment,tz_name timezone,engine_version engineVersion,metric_mode"
          + " metricMode,config_version version,ops_enabled opsEnabled,policy_json"
          + " policy,seeds_json seeds,exists(select 1 from secret_binding b where"
          + " b.cluster_id=sr_cluster.id and b.purpose='MONITOR' and b.enabled=1) hasMonitor,"
          + " exists(select 1 from secret_binding w where w.cluster_id=sr_cluster.id and"
          + " w.enabled=1 and w.purpose='MONITOR' and w.provider_ref='@web') webMonitor from"
          + " sr_cluster where enabled=1";

  J get(String c) {
    return status(db.need(cols + " and id=?", c));
  }

  static List<String> seeds(J row) {
    return parse("{\"v\":" + row.s("seeds") + "}").strings("v");
  }

  J status(J r) {
    var addresses = seeds(r);
    List<String> pending = r.b("webMonitor") ? List.of() : cfg.pendingHosts(addresses);
    J state = db.doc(r.s("id"), "health");
    boolean fresh =
        state.containsKey("lastSuccessAt")
            && ms(state.s("lastSuccessAt"))
                > now() - Math.max(60, r.obj("policy").n("scrapeSec", 15) * 3) * 1000;
    return r.with(
        "id",
        r.s("id"),
        "lastSuccessAt",
        state.get("lastSuccessAt"),
        "monitorTls",
        r.b("webMonitor") && db.doc(r.s("id"), WebMonitor.DOC).b("tls"),
        "seedAddresses",
        addresses,
        "pendingHosts",
        pending,
        "status",
        !pending.isEmpty()
            ? "PENDING_APPROVAL"
            : !cfg.mock() && !r.b("hasMonitor")
                ? "PENDING_MONITOR"
                : state.s("status").equals("CONNECTING")
                    ? (state.n("connectingUntil") > now() ? "CONNECTING" : "OFFLINE")
                    : fresh ? state.s("status", "UNKNOWN") : "OFFLINE");
  }

  static J retention() {
    return j(
        "rawMetricHours",
        48,
        "minuteDays",
        14,
        "quarterHourDays",
        90,
        "executionDays",
        14,
        "profileDays",
        7,
        "taskLogDays",
        30,
        "auditDays",
        180,
        "collectorDays",
        1,
        "loadDays",
        7,
        "editorDays",
        30,
        "storageDays",
        90,
        "autoClean",
        true);
  }

  void validate(J b) {
    valid(b.s("clusterKey").matches("[a-zA-Z0-9_-]{1,64}") && !b.s("name").isBlank());
    ZoneId.of(b.s("timezone"));
    List<String> addresses = b.strings("seedAddresses");
    check(
        !addresses.isEmpty() && (cfg.mock() || addresses.stream().allMatch(Settings::validSeed)),
        422,
        "请填写有效的 FE 主机名或 IPv4 地址，端口范围为 1 到 65535");
    valid(b.s("metricMode", "DIRECT").equals("DIRECT"));
    if (b.containsKey("auditDir") || b.containsKey("hostAccess"))
      valid(b.containsKey("connection") || b.b("reuseConnection"));
    if (b.containsKey("connection") || b.b("reuseConnection")) {
      valid(
          !b.b("registerOnly")
              && !b.containsKey("monitorAlias")
              && !b.containsKey("monitorBindingId")
              && !b.obj("policy").b("opsEnabled"));
    } else if (b.b("registerOnly")) {
      check(
          !b.obj("policy").b("opsEnabled")
              && !b.containsKey("monitorAlias")
              && !b.containsKey("monitorBindingId"),
          422,
          "仅登记时不可绑定凭据或启用运维操作");
    } else cfg.requireApproved(addresses);
    check(cfg.mock() || cfg.execution() || !b.obj("policy").b("opsEnabled"), 422, "真实变更未开放");
  }

  String add(J b) {
    valid(!b.b("reuseConnection"));
    validate(b);
    WebMonitor.Verified verified =
        b.containsKey("connection")
            ? web.verify(b.strings("seedAddresses"), b.obj("connection"), b.s("timezone"))
            : null;
    String alias = b.s("monitorAlias");
    if (!alias.isEmpty()) {
      valid(!alias.startsWith("fleet_"));
      if (!cfg.mock()) cfg.secret(alias);
    }
    J policy = b.obj("policy").with("scrapeSec", 15, "retention", retention());
    db.run(
        "insert into"
            + " sr_cluster(cluster_key,display_name,environment_code,deployment,tz_name,seeds_json,metric_mode,policy_json,enabled,ops_enabled,config_version,created_at,updated_at)"
            + " values(?,?,?,?,?,?,?,?,1,?,1,now(3),now(3))",
        b.s("clusterKey"),
        b.s("name"),
        b.s("environment"),
        b.s("deployment"),
        b.s("timezone"),
        json(b.get("seedAddresses")),
        "DIRECT",
        json(policy),
        policy.b("opsEnabled"));
    String c = db.id();
    if (verified != null) {
      web.bind(c, verified);
      HostAccess.configure(web, c, verified, b);
    }
    if (!alias.isEmpty())
      db.run(
          "insert into secret_binding values(null,?,'MONITOR','monitor',?,1,1,now(3))", c, alias);
    db.run("insert into cluster_guard values(?,null,0,null,null,'FREE',now(3))", c);
    int i = 0;
    for (String k : List.of("cpuPct", "memPct", "diskPct", "latencyP95Ms")) {
      J rule =
          j(
              "enabled",
              true,
              "severity",
              "WARNING",
              "expressionKey",
              k,
              "threshold",
              i == 3 ? 5000 : 85,
              "durationSec",
              30,
              "recoverySec",
              60,
              "version",
              1);
      db.run(
          "insert into alert_rule values(null,?,?,?,'WARNING',1,?,1,0,now(3))",
          c,
          k,
          List.of("CPU 使用率", "内存使用率", "磁盘使用率", "查询 P95").get(i++),
          json(rule));
    }
    if (!cfg.mock()) EngineMetrics.provision(db, c);
    AlertSignals.provision(db, c);
    return c;
  }

  J settings(String c) {
    J r = get(c);
    return r.obj("policy")
        .with(
            "slowThresholdMs",
            null,
            "retention",
            retention().merge(r.obj("policy").obj("retention")))
        .with(
            "cluster",
            r,
            "opsEnabled",
            r.b("opsEnabled") && (cfg.mock() || cfg.execution()),
            "capabilities",
            caps(c),
            "lastSuccessAt",
            r.get("lastSuccessAt"),
            "roleSummary",
            cfg.mock()
                ? "合成数据 · 模拟执行"
                : cfg.execution() && r.b("opsEnabled") ? "真实采集 · 受控变更" : "真实采集 · 节点启停未开放");
  }

  List<J> caps(String c) {
    return db.rows(
        "select target_key target,feature_key 'key',if(expires_at<now(3),'STALE',result_code)"
            + " state,reason_code reasonCode,checked_at checkedAt,expires_at expiresAt from"
            + " capability where cluster_id=? order by target_key,feature_key",
        c);
  }

  Object handle(Request x, String op) {
    String c = x.c;
    J b = x.b;
    switch (op) {
      case "getClusters":
        return x.page(
            db.rows(cols).stream()
                .filter(r -> !auth.grant(x.user, r.s("id")).strings("actions").isEmpty())
                .map(this::status)
                .toList());
      case "postClusters":
        String created = add(b);
        x.detail.with(
            "clusterId",
            created,
            "registerOnly",
            b.b("registerOnly"),
            "monitorBound",
            b.containsKey("monitorAlias") || b.containsKey("connection"));
        return get(created);
      case "delete":
        {
          x.require("ADMIN");
          J current =
              db.need(
                  "select cluster_key k,config_version v,display_name name from sr_cluster where"
                      + " id=? and enabled=1 for update",
                  c);
          version(
              current.n("v") == b.n("expectedVersion") && current.s("k").equals(b.s("clusterKey")));
          J guard =
              db.one(
                  "select task_id tid,guard_state state from cluster_guard where cluster_id=? for"
                      + " update",
                  c);
          check(
              (guard == null || guard.s("tid").isBlank() && in(guard.s("state"), "FREE", "IDLE"))
                  && db.count(
                          "select count(*) from op_task where cluster_id=? and ended_at is null", c)
                      == 0
                  && db.count(
                          "select count(*) from fleet_job where locked_site is not null and"
                              + " (cluster_id=? or site=?)",
                          c,
                          current.s("k"))
                      == 0,
              409,
              "有进行中或待核对的运维任务，请先处理后再移除");
          check(
              db.count(
                      "select count(*) from notify_outbox where cluster_id=? and"
                          + " state_code='SENDING'",
                      c)
                  == 0,
              409,
              "正在发送通知，请稍后重试");
          db.run(
              "update notify_outbox set state_code='SKIPPED',last_error='集群已移除' where cluster_id=?"
                  + " and state_code in ('PENDING','RETRY')",
              c);
          db.run("update secret_binding set enabled=0 where cluster_id=?", c);
          db.run(
              "delete from platform_document where cluster_id=? and doc_key in (?,?, 'ding')",
              c,
              WebMonitor.DOC,
              Sources.DOC);
          for (String table : List.of("scope_entry", "action_grant", "user_cluster"))
            db.run("delete from " + table + " where cluster_id=?", c);
          db.run(
              "update sr_cluster set"
                  + " enabled=0,ops_enabled=0,cluster_key=concat('removed:',id),config_version=config_version+1,updated_at=now(3)"
                  + " where id=?",
              c);
          x.detail.with("clusterId", c, "clusterKey", current.s("k"), "name", current.s("name"));
          return x.receipt();
        }
      case "put":
        {
          valid(!b.containsKey("monitorAlias") && !b.containsKey("registerOnly"));
          validate(b);
          J r = get(c);
          version(b.n("version") == r.n("version"));
          valid(r.s("clusterKey").equals(b.s("clusterKey")));
          if (b.containsKey("connection") || b.b("reuseConnection")) {
            if (b.b("reuseConnection")) valid(r.b("webMonitor"));
            var seeds = b.strings("seedAddresses");
            var verified = web.verify(seeds, web.login(c, b, seeds), b.s("timezone"));
            version(
                db.run(
                        "update sr_cluster set"
                            + " display_name=?,environment_code=?,deployment=?,seeds_json=?,metric_mode='DIRECT',tz_name=?,config_version=config_version+1,updated_at=now(3)"
                            + " where id=? and config_version=?",
                        b.s("name"),
                        b.s("environment"),
                        b.s("deployment"),
                        json(b.strings("seedAddresses")),
                        b.s("timezone"),
                        c,
                        b.n("version"))
                    == 1);
            if (!b.b("reuseConnection")) web.bind(c, verified);
            HostAccess.configure(web, c, verified, b);
            x.detail.with("monitorBound", true, "connectionUpdated", true);
            return get(c);
          }
          check(
              JSON.valueToTree(b.get("seedAddresses"))
                  .equals(JSON.valueToTree(parse("{\"a\":" + r.s("seeds") + "}").get("a"))),
              422,
              "入口变更需重新登记集群");
          version(
              db.run(
                      "update sr_cluster set"
                          + " display_name=?,environment_code=?,metric_mode=?,tz_name=?,config_version=config_version+1,updated_at=now(3)"
                          + " where id=? and config_version=?",
                      b.s("name"),
                      b.s("environment"),
                      "DIRECT",
                      b.s("timezone"),
                      c,
                      b.n("version"))
                  == 1);
          return get(c);
        }
      case "getSettings":
        return settings(c);
      case "putSettings":
        J merged = settings(c).obj("retention").merge(b.obj("retention"));
        b.with("retention", merged);
        if (b.b("opsEnabled")) cfg.requireApproved(seeds(get(c)));
        check(!b.b("opsEnabled") || cfg.mock() || cfg.execution(), 422, "引擎仅开放监控，未核准执行模板");
        version(
            db.run(
                    "update sr_cluster set"
                        + " ops_enabled=?,policy_json=?,config_version=config_version+1,updated_at=now(3)"
                        + " where id=? and config_version=?",
                    b.b("opsEnabled"),
                    json(get(c).obj("policy").merge(b)),
                    c,
                    b.n("expectedVersion"))
                == 1);
        return settings(c);
      case "getBindings":
        return x.page(
            db
                .rows(
                    "select id,purpose,binding_name name,version_no version,enabled from"
                        + " secret_binding where cluster_id=?",
                    c)
                .stream()
                .filter(r -> x.eq(r, "purpose"))
                .toList());
      case "postBindings":
        {
          if (b.s("purpose").equals("MONITOR")) {
            J registered = get(c);
            check(!registered.b("webMonitor"), 422, "请在连接配置中更新数据库账号和密码");
            cfg.requireApproved(seeds(registered));
          }
          String ref = b.s("providerRef");
          valid(!ref.startsWith("fleet_"));
          valid(
              in(b.s("purpose"), "MONITOR", "SSH", "DING", "AUDIT")
                  && b.s("name").matches("[\\p{L}0-9_-]{1,64}"));
          if (!cfg.mock()) cfg.secret(ref);
          J prior =
              db.one(
                  "select id,version_no v from secret_binding where cluster_id=? and purpose=? and"
                      + " binding_name=? for update",
                  c,
                  b.s("purpose"),
                  b.s("name"));
          if (prior == null)
            db.run(
                "insert into secret_binding values(null,?,?,?,?,1,1,now(3))",
                c,
                b.s("purpose"),
                b.s("name"),
                ref);
          else {
            version(b.n("version") == prior.n("v"));
            db.run(
                "update secret_binding set provider_ref=?,rotated_at=now(3),version_no=version_no+1"
                    + " where id=?",
                ref,
                prior.s("id"));
          }
          return db.need(
              "select id,purpose,binding_name name,version_no version,enabled from secret_binding"
                  + " where cluster_id=? and purpose=? and binding_name=?",
              c,
              b.s("purpose"),
              b.s("name"));
        }
      case "postProbe":
      case "getCapabilities":
        return caps(c);
      case "getCollectors":
        var rows =
            db.rows(
                "select s.collector_key 'key',s.target_key target,s.last_ok"
                    + " lastSuccessAt,s.last_attempt lastAttemptAt,case when p.expires_at<now(3)"
                    + " then 'STALE' when p.result_code='UNSUPPORTED' then 'UNSUPPORTED' when"
                    + " s.last_error is null then 'OK' when s.last_error='DENIED' then 'DENIED'"
                    + " else 'GAP' end status,timestampdiff(second,s.last_ok,now())"
                    + " lagSec,s.failure_count lostWindows,s.total_errors"
                    + " totalErrors,coalesce(p.reason_code,s.last_error) reasonCode from"
                    + " collector_state s left join capability p on p.cluster_id=s.cluster_id and"
                    + " p.target_key=s.target_key and p.feature_key=s.collector_key where"
                    + " s.cluster_id=?",
                c);
        return CollectionStatus.present(
            rows,
            db.doc(c, "collection.routes"),
            db.doc(c, "collection.rates").with("auditLatency", db.doc(c, "latency.audit")),
            db.doc(c, Sources.DISCOVERY),
            db.rows(
                "select id,host_name host,node_kind kind from sr_node where cluster_id=? and"
                    + " retired_at is null",
                c));
      default:
        throw fail(404, "接口不存在");
    }
  }
}

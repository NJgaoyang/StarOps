package com.starops;

import static com.starops.J.*;
import static com.starops.StarRocks3322Adapter.*;

import java.sql.Connection;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;
import java.util.stream.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

interface Simulation {
  void initialize();

  void poll(String c);

  void perform(String c, J step);

  List<J> logs(String c, String id);
}

@Component
class PollScheduler {
  @Autowired Sources sources;
  @Autowired Cluster cluster;
  @Autowired Db db;
  @Autowired StarRocks3322Adapter sr;
  @Autowired Settings cfg;
  @Autowired Metrics metrics;
  @Autowired Queries queries;
  @Autowired AuditReader fileAudit;
  @Autowired Governance governance;
  @Autowired Notifications notifications;
  @Autowired Optional<Simulation> fixture;
  final Map<String, Long> due = new ConcurrentHashMap<>();
  volatile boolean ready;
  final Set<String> readingLogs = ConcurrentHashMap.newKeySet();
  final Set<String> active = ConcurrentHashMap.newKeySet();
  final ExecutorService pool = Executors.newFixedThreadPool(4);

  @org.springframework.context.event.EventListener(
      org.springframework.boot.context.event.ApplicationReadyEvent.class)
  void ready() {
    if (cfg.cli()) return;
    J mode = db.doc("0", "mode");
    check(mode.isEmpty() || mode.s("mode").equals(cfg.mode()), 409, "模拟和真实管理库必须隔离");
    if (!cfg.mock()) cluster.web.verifyStoredCredentials();
    // Only bootstrap a new direct deployment. Never restore credentials on restart.
    if (!cfg.mock()
        && !cfg.secure()
        && mode.isEmpty()
        && db.count("select count(*) from app_user") == 0)
      cluster.auth.local("admin", Auth.DEFAULT_ADMIN_PASSWORD, true);
    db.save("0", "mode", j("mode", cfg.mode()));
    if (cfg.mock())
      fixture.orElseThrow(() -> new IllegalStateException("发行版请设置 STAROPS_MODE=LIVE")).initialize();
    else {
      if (cfg.secure()) {
        check(cfg.origin().matches("https://[A-Za-z0-9.-]+(:[0-9]{1,5})?"), 400, "请设置外部 HTTPS 地址");
        J admin =
            db.one(
                "select password_hash h from app_user where login_name='admin' and deleted_at is"
                    + " null");
        check(
            admin == null
                || !cluster.auth.encoder.matches(Auth.DEFAULT_ADMIN_PASSWORD, admin.s("h")),
            409,
            "请先通过 bin/password.sh 更换测试密码");
      }
      db.run(
          "update sr_cluster set metric_mode='DIRECT',config_version=config_version+1 where"
              + " metric_mode<>'DIRECT'");
      for (J row : db.rows("select id from sr_cluster where enabled=1"))
        EngineMetrics.provision(db, row.s("id"));
    }
    for (J row : db.rows("select id from sr_cluster where enabled=1"))
      AlertSignals.provision(db, row.s("id"));
    ready = true;
  }

  // 一秒调度的微小延迟不能逐轮累加。错过整轮时从当前时刻重新计时，不补跑。
  static long nextPoll(long planned, long now, long interval) {
    return (now - planned >= interval ? now : planned) + interval;
  }

  @Scheduled(fixedDelay = 1000, initialDelay = 3000)
  void tick() {
    if (cfg.cli() || !ready) return;
    for (J row : db.rows("select id,policy_json policy from sr_cluster where enabled=1")) {
      String c = row.s("id");
      if (active.contains(c)) continue;
      long current = now(), planned = due.getOrDefault(c, current);
      boolean all = planned <= current;
      if (!all && (cfg.mock() || due.getOrDefault("sql" + c, 0L) > current)) continue;
      if (all) due.put(c, nextPoll(planned, current, row.obj("policy").n("scrapeSec", 15) * 1000));
      due.put("sql" + c, current + 5000);
      pool.submit(() -> collect(c, all));
    }
  }

  // Read all mounted FE logs independently of seed routing and slow network probes.
  @Scheduled(fixedDelay = 2500, initialDelay = 3000)
  void auditFiles() {
    if (!ready || cfg.cli() || cfg.mock()) return;
    for (J row :
        db.rows(
            "select n.id,n.cluster_id c from sr_node n join sr_cluster s on s.id=n.cluster_id where"
                + " s.enabled=1 and n.node_kind='FE' and n.retired_at is null")) {
      String c = row.s("c"), nid = row.s("id");
      if (!fileAudit.mounted(c, nid) || !readingLogs.add(nid)) continue;
      Thread.startVirtualThread(
          () -> {
            try {
              probe(
                  c,
                  "audit",
                  nid,
                  () -> {
                    long until = now() + 4000;
                    while (fileAudit.poll(c, nid) && now() < until) {}
                  });
            } finally {
              readingLogs.remove(nid);
            }
          });
    }
  }

  void mark(String c, String key, String target, String error) {
    boolean skipped =
        error != null
            && error.startsWith("NO_")
            && !in(error, "NO_EVIDENCE", "NO_SAMPLE", "NO_TOPOLOGY");
    db.run(
        """
insert into collector_state values(?,?,?,null,if(? is null,now(3),null),now(3),?,if(? is null,0,1),now(3),null,null,1,0)
on duplicate key update last_ok=if(values(last_error) is null,now(3),last_ok),last_attempt=now(3),last_error=values(last_error),failure_count=if(values(last_error) is null or values(failure_count)=0,0,failure_count+1)
""",
        c,
        key,
        target,
        error,
        error,
        skipped ? null : error);
    if (error != null && !skipped) {
      db.run(
          "update collector_state set total_errors=total_errors+1 where cluster_id=? and"
              + " collector_key=? and target_key=?",
          c,
          key,
          target);
      db.run(
          "insert into collector_gap select"
              + " null,cluster_id,collector_key,target_key,coalesce(last_ok,last_attempt),null,last_error,'OPEN',null"
              + " from collector_state where cluster_id=? and collector_key=? and target_key=? and"
              + " failure_count=1",
          c,
          key,
          target);
      notifications.collector(c, key, target, false);
    } else if (error == null) {
      int closed =
          db.run(
              "update collector_gap set ended_at=now(3),recovered_at=now(3),status_code='RECOVERED'"
                  + " where cluster_id=? and collector_key=? and target_key=? and ended_at is null",
              c,
              key,
              target);
      if (closed > 0) notifications.collector(c, key, target, true);
    }
    db.run(
        "replace into capability values(?,?,?,?,null,?,now(3),now(3)+interval 3 minute)",
        c,
        target,
        key,
        error == null
            ? "SUPPORTED"
            : error.equals("DENIED") ? "DENIED" : skipped ? "UNSUPPORTED" : "UNKNOWN",
        error);
  }

  interface Checked {
    void run() throws Exception;
  }

  void probe(String c, String k, String target, Checked call) {
    try {
      call.run();
    } catch (Exception e) {
      mark(c, k, target, error(e));
      return;
    }
    mark(c, k, target, null);
  }

  String error(Exception e) {
    if (e instanceof java.sql.SQLException sql) return Discovery.error(sql);
    if (e instanceof Fault
        && in(
            e.getMessage(),
            "WRONG_METRICS",
            "NO_QUERY_DETAIL",
            "NO_COLLECT_AUTH",
            "NO_HOST_MAPPING",
            "HOST_PARTIAL",
            "SSH_SFTP",
            "SSH_AUDIT_DENIED",
            "SSH_AUDIT_NOT_FOUND",
            "SSH_AUDIT_MULTIPLE",
            "SSH_AUDIT_READ",
            "AUDIT_LINE_LONG",
            "SSH_LOGIN",
            "SSH_CONNECT",
            "SSH_READ",
            "SSH_HOST_KEY")) return e.getMessage();
    return e instanceof Fault ? "NO_EVIDENCE" : e.getClass().getSimpleName();
  }

  Set<String> remoteAudit(String c, List<J> nodes, J extensions, J logs) {
    Map<String, J> enabled = new HashMap<>();
    for (J host : extensions.list("hosts"))
      if (host.b("auditEnabled")) enabled.put(host.s("host"), host);
    var pending =
        nodes.stream()
            .filter(
                n ->
                    n.s("kind").equals("FE")
                        && !logs.containsKey(n.s("id"))
                        && enabled.containsKey(n.s("host")))
            .toList();
    Set<String> ids = new HashSet<>();
    for (J result :
        Sources.parallel(
            pending,
            n -> {
              String id = n.s("id");
              J r = j("id", id);
              if (readingLogs.add(id)) {
                try {
                  probe(
                      c,
                      "audit",
                      id,
                      () -> {
                        SshAudit.read(cfg, enabled.get(n.s("host")), fileAudit, c, id);
                        r.with("ok", true);
                      });
                } finally {
                  readingLogs.remove(id);
                }
              }
              return r;
            })) {
      ids.add(result.s("id"));
      if (result.b("ok")) logs.with(result.s("id"), "SSH 审计日志 · fe.audit.log");
    }
    return ids;
  }

  void collect(String c, boolean all) {
    collect(c, all, false);
  }

  boolean reserve(String c, boolean force) {
    long end = now() + 30000;
    while (!active.add(c)) {
      if (!force) return false;
      check(now() < end, 409, "上次采集仍在运行，请稍后重试");
      try {
        Thread.sleep(100);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw fail(409, "检测已中断");
      }
    }
    return true;
  }

  void collect(String c, boolean all, boolean force) {
    if (cfg.cli() || !reserve(c, force)) return;
    boolean topologyObserved = false;
    Thread thread = Thread.currentThread();
    String oldName = thread.getName();
    try {
      if (!cfg.mock()
          && db.count("select count(*) from sr_cluster where id=? and enabled=1", c) == 0) return;
      thread.setName(SqlSource.NAME);
      if (force)
        db.run(
            "delete from platform_document where cluster_id=? and doc_key='monitor.discovery.v1'",
            c);
      if (cfg.mock()) {
        fixture.orElseThrow().poll(c);
        return;
      }
      J binding =
          db.one(
              "select provider_ref ref from secret_binding where purpose='MONITOR' and cluster_id=?"
                  + " and enabled=1 order by rotated_at desc limit 1",
              c);
      if (binding == null) {
        mark(c, "topology", "cluster", "NO_BINDING");
        return;
      }
      J cl = cluster.get(c);
      if (!cl.strings("pendingHosts").isEmpty()) {
        mark(c, "topology", "cluster", "NO_APPROVED_ENDPOINT");
        return;
      }
      Properties props = cluster.web.read(c, binding.s("ref"));
      J extensions = sources.saved(c);
      Sources.apply(props, extensions);
      // External audit and attempt tables contain wall times in the source zone.
      ZoneId sourceZone = ZoneId.of(props.getProperty("zone", cl.s("timezone")));
      ZoneId zone = BEIJING;
      List<String> seeds = parse("{\"v\":" + cl.s("seeds") + "}").strings("v");
      boolean healthy = false, denied = false;
      List<J> nodes = new ArrayList<>();
      List<J> feRoutes = null;
      for (String seed : seeds) {
        try (Connection conn = sr.connect(seed, props, 6000, true)) {
          List<J> advertised = List.of();
          if (all) mark(c, "jdbc", seed, null);
          if (all && !healthy) {
            nodes.clear();
            advertised = query(conn, "SHOW FRONTENDS");
            if (props instanceof WebMonitor.Account account && !account.clusterId.isBlank())
              check(
                  advertised.stream().allMatch(r -> account.clusterId.equals(r.s("clusterid"))),
                  409,
                  "入口集群身份已变化");
            for (J r : advertised) nodes.add(node(r, true, zone));
            valid(!nodes.isEmpty());
            for (J r : query(conn, "SHOW BACKENDS")) nodes.add(node(r, false, zone));
            for (J n : nodes) {
              String host = n.s("host");
              if (props instanceof WebMonitor.Account a
                  && !a.mapped.contains(n.s("engineId"))
                  && !props.containsKey("override." + Sources.endpoint(n))
                  && Settings.validSeed(host + ":" + n.s("httpPort")))
                props.putIfAbsent(Sources.endpoint(n), host + ":" + n.s("httpPort"));
            }
            J routes = NodeRoutes.resolve(nodes, seeds, props, force);
            for (J n : nodes) {
              String key = Sources.endpoint(n);
              n.with("displayAddress", Desk.displayAddress(n.s("host"), props.getProperty(key)));
            }
            db.atomic(
                () -> {
                  topology(c, nodes, cl.obj("policy").n("scrapeSec"));
                  return null;
                });
            J localLogs = fileAudit.match(c, nodes, seeds);
            J logs = localLogs.copy();
            Set<String> remote = remoteAudit(c, nodes, extensions, logs);
            db.save(
                c,
                "collection.routes",
                j(
                    "logs",
                    logs,
                    "localLogs",
                    localLogs,
                    "nodes",
                    routes,
                    "version",
                    cl.n("version")));
            mark(c, "topology", "cluster", null);
            healthy = true;
            topologyObserved = true;
            probe(c, "alert_state", "cluster", () -> governance.topology(c, nodes));
            J found = sources.inspect(c, conn, props, cl.n("version"));
            mark(c, "replica_status", "cluster", found.s("replicaProbeTableError", null));
            probe(
                c,
                "host_metrics",
                "cluster",
                () ->
                    machines(
                        c, nodes, props, extensions, cl.obj("policy").n("scrapeSec", 15) * 1000));
            probe(c, "storage", "cluster", () -> db.save(c, "storage", storage(conn)));
            probe(
                c,
                "loads",
                "cluster",
                () -> queries.workloads(c, "load", loads(conn), zone, false));
            probe(
                c,
                "stream",
                "cluster",
                () ->
                    queries.workloads(
                        c,
                        "stream",
                        query(conn, STREAM),
                        zone,
                        Boolean.parseBoolean(props.getProperty("calibrated"))));
            probe(
                c, "mv", "cluster", () -> queries.workloads(c, "mv", query(conn, MV), zone, false));
            if (!props.containsKey("latencyTable"))
              mark(
                  c,
                  "latency_distribution",
                  "cluster",
                  found.s("latencyTableError", "NO_DISTRIBUTION"));
            if (props.containsKey("latencyTable"))
              probe(
                  c,
                  "latency_distribution",
                  "cluster",
                  () ->
                      Distributions.collect(db, c, conn, props.getProperty("latencyTable"), nodes));
            if (!props.containsKey("attemptTable"))
              mark(c, "attempts", "cluster", found.s("attemptTableError", "NO_ATTEMPT_TABLE"));
            if (props.containsKey("attemptTable"))
              probe(c, "attempts", "cluster", () -> queries.attempts(c, conn, props, sourceZone));
            for (J fe : nodes)
              if (fe.s("kind").equals("FE")) {
                String id = fe.s("id");
                if (remote.contains(id)) continue;
                if (localLogs.containsKey(id)) {
                  if (force && readingLogs.add(id)) {
                    try {
                      probe(c, "audit", id, () -> fileAudit.poll(c, id));
                    } finally {
                      readingLogs.remove(id);
                    }
                  }
                } else if (props.containsKey("auditTable") || logs.isEmpty()) {
                  db.run(
                      "delete from collector_state where cluster_id=? and target_key=? and"
                          + " collector_key='audit'",
                      c,
                      id);
                  db.run(
                      "delete from capability where cluster_id=? and target_key=? and"
                          + " feature_key='audit'",
                      c,
                      id);
                }
              }
            if (props.containsKey("auditTable"))
              probe(c, "audit", "cluster", () -> queries.audit(c, conn, props, sourceZone));
            else if (logs.isEmpty() && remote.isEmpty())
              mark(
                  c,
                  "audit",
                  "cluster",
                  Boolean.parseBoolean(props.getProperty("auditFile"))
                      ? "MISSING_AUDIT_FILE"
                      : found.s("auditTableError", "NO_AUDIT_TABLE"));
            else {
              db.run(
                  "delete from capability where cluster_id=? and target_key='cluster' and"
                      + " feature_key='audit'",
                  c);
              db.run(
                  "delete from collector_state where cluster_id=? and target_key='cluster' and"
                      + " collector_key='audit'",
                  c);
              for (J n : nodes)
                if (n.s("kind").equals("FE")
                    && !logs.containsKey(n.s("id"))
                    && !remote.contains(n.s("id")))
                  mark(c, "audit", n.s("id"), "MISSING_AUDIT_FILE");
            }
          }
          if (feRoutes == null) {
            var fes = frontends(c);
            if (fes.size() > 1
                && advertised.isEmpty()
                && props instanceof WebMonitor.Account
                && fes.stream().anyMatch(fe -> !fe.b("recent")))
              advertised = query(conn, "SHOW FRONTENDS");
            feRoutes = sessionTargets(fes, seeds, props, advertised);
          }
          J fe = feRoutes.stream().filter(n -> n.s("seed").equals(seed)).findFirst().orElse(null);
          if (fe != null) {
            String nid = fe.s("id");
            probe(c, "current_queries", nid, () -> queries.live(c, nid, conn, zone));
            String addr = props.getProperty("fe." + fe.s("host"));
            String detailKey = "detail:" + c + ":" + nid;
            boolean authorized =
                Boolean.parseBoolean(props.getProperty("queryDetail"))
                    && !Boolean.parseBoolean(props.getProperty("anonymous.fe." + fe.s("host")));
            if (addr == null) mark(c, "query_detail", nid, "NO_APPROVED_ENDPOINT");
            else if (authorized || force || due.getOrDefault(detailKey, 0L) <= now()) {
              try {
                String target = authorized ? addr : WebMonitor.destination(addr, cfg, false);
                queries.detail(c, nid, fe.s("generation"), sr, target, authorized ? props : null);
                due.remove(detailKey);
                mark(c, "query_detail", nid, null);
              } catch (Exception e) {
                if (!authorized) due.put(detailKey, now() + 60000);
                mark(c, "query_detail", nid, error(e));
              }
            }
            if (all) probe(c, "profile", nid, () -> queries.profiles(c, nid, conn, zone));
          }
        } catch (Exception e) {
          if (all && !healthy && error(e).equals("DENIED")) denied = true;
          mark(c, "jdbc", seed, error(e));
        }
      }
      // 代理命中离线后端时，其余 FE 的当前查询仍可通过最近确认的拓扑读取。
      if (feRoutes == null) feRoutes = sessionTargets(frontends(c), seeds, props, List.of());
      Sources.parallel(
          feRoutes.stream().filter(n -> n.b("discovered")).toList(),
          fe -> {
            String previous = Thread.currentThread().getName();
            try {
              Thread.currentThread().setName(SqlSource.NAME);
              probe(
                  c,
                  "current_queries",
                  fe.s("id"),
                  () -> {
                    try (Connection direct = sr.connectFe(fe, props, true)) {
                      queries.live(c, fe.s("id"), direct, zone);
                    }
                  });
              return true;
            } finally {
              Thread.currentThread().setName(previous);
            }
          });
      if (all)
        governance.availability(c, healthy, cl.obj("policy").n("scrapeSec", 15) * 1000, metrics);
      if (all && healthy) {
        db.run(
            "delete from capability where cluster_id=? and feature_key='jdbc' and"
                + " expires_at<now(3)",
            c);
        var readings = scrape(c, nodes, props, cl);

        try {
          Latency.refresh(db, c, nodes);
        } catch (RuntimeException error) {
          db.save(c, "latency.audit", db.doc(c, "latency.audit").with("failed", true));
        }
        governance.evaluate(c, readings);
      }
      if (all && !healthy) {
        String reason = denied ? "DENIED" : "UNREACHABLE";
        mark(c, "topology", "cluster", reason);
        mark(c, "replica_status", "cluster", denied ? "NO_TOPOLOGY" : "UNREACHABLE");
        offline(c, reason);
      }
    } catch (Exception e) {
      mark(c, all ? "topology" : "current_queries", "cluster", error(e));
      if (all && !topologyObserved) offline(c, error(e));
    } finally {
      thread.setName(oldName);
      active.remove(c);
    }
  }

  void offline(String c, String reason) {
    db.save(c, "health", db.doc(c, "health").with("status", "OFFLINE"));
    probe(c, "alert_state", "cluster", () -> governance.offline(c, reason));
  }

  List<J> frontends(String c) {
    return db.rows(
        "select id,engine_id engineId,host_name host,query_port port,last_start generation,"
            + " (observed_at between now(3)-interval 5 minute and now(3)) recent from sr_node where"
            + " cluster_id=? and node_kind='FE' and retired_at is null order by id",
        c);
  }

  static List<J> sessionTargets(
      List<J> fes, List<String> seeds, Properties props, List<J> advertised) {
    var targets = new ArrayList<J>();
    var seen = new HashSet<String>();
    for (var fe : fes) {
      String endpoint = fe.s("host") + ":" + fe.s("port");
      // 只有单 FE 才能把非标准端口或容器映射入口唯一归属给一个节点。
      String direct =
          fes.size() == 1
              ? seeds.getFirst()
              : seeds.stream()
                  .filter(
                      seed ->
                          seed.equalsIgnoreCase(endpoint)
                              || !(props instanceof WebMonitor.Account)
                                  && seed.equals(props.getProperty("jdbc." + fe.s("host"))))
                  .findFirst()
                  .orElse("");
      if (!direct.isEmpty()) {
        if (seen.add(direct)) targets.add(fe.copy().with("seed", direct));
      } else if (props instanceof WebMonitor.Account account
          && !account.clusterId.isBlank()
          && fe.s("engineId").startsWith(account.clusterId + ":")
          && Settings.validSeed(endpoint)
          && (advertised.isEmpty()
              ? fe.b("recent")
              : advertised.stream().anyMatch(r -> matchesFe(fe, r)))
          && seen.add(endpoint)) {
        targets.add(fe.copy().with("seed", endpoint, "discovered", true));
      }
    }
    return targets;
  }

  void topology(String c, List<J> nodes, long interval) {
    long at = now();
    String version = nodes.getFirst().s("engineVersion");
    db.run("update sr_cluster set engine_version=? where id=?", version, c);
    for (J n : nodes) {
      String kind = n.s("kind"), engine = n.s("engineId"), key = kind + ":" + engine;
      J prior =
          db.one(
              "select id,host_name host,service_port port,engine_version build from sr_node where"
                  + " cluster_id=? and node_key=?",
              c,
              key);
      if (prior != null
          && (!prior.s("host").equals(n.s("host"))
              || prior.n("port") != n.n("servicePort")
              || !prior.s("build").equals(n.s("engineVersion"))))
        db.run(
            "update sr_node set approval_state='PENDING',approval_ref=null,version_no=version_no+1"
                + " where id=?",
            prior.s("id"));
      if (prior != null
          && db.count(
                  "select count(*) from sr_node where id=? and approval_state<>'APPROVED'",
                  prior.s("id"))
              > 0)
        db.run(
            "update ssh_target set enabled=0,test_state='STALE' where node_id=? and enabled=1",
            prior.s("id"));
      db.run(
          """
insert into sr_node(cluster_id,node_key,node_kind,engine_id,host_name,query_port,http_port,service_port,role_code,alive_state,engine_version,last_start,last_heartbeat,journal_id,observed_at,facts_json,version_no,approval_state)
values(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,1,?) on duplicate key update id=last_insert_id(id),host_name=values(host_name),query_port=values(query_port),service_port=values(service_port),http_port=values(http_port),role_code=values(role_code),alive_state=values(alive_state),engine_version=values(engine_version),last_start=values(last_start),last_heartbeat=values(last_heartbeat),journal_id=values(journal_id),observed_at=values(observed_at),facts_json=values(facts_json),retired_at=null
""",
          c,
          key,
          kind,
          engine,
          n.s("host"),
          n.get("queryPort"),
          n.n("httpPort"),
          n.n("servicePort"),
          n.s("role"),
          n.b("alive") ? "ONLINE" : "OFFLINE",
          n.s("engineVersion"),
          n.containsKey("startedAt") ? ts(ms(n.s("startedAt"))) : null,
          n.containsKey("lastHeartbeat") ? ts(ms(n.s("lastHeartbeat"))) : null,
          n.get("journal"),
          ts(at),
          json(n),
          cfg.mock() ? "APPROVED" : "PENDING");
      n.with("id", db.id());
      for (String k : List.of("cpu", "mem", "disk"))
        if (n.containsKey(k + "Pct"))
          metrics.sample(
              c, n.s("id"), k + "_pct", n.num(k + "Pct"), n.s("startedAt"), at, interval * 1000);
    }
    db.run(
        "update sr_node set retired_at=now(3),approval_state='RETIRED',version_no=version_no+1"
            + " where cluster_id=? and observed_at<? and retired_at is null",
        c,
        ts(at));
    db.run(
        "update ssh_target t join sr_node n on n.id=t.node_id set t.enabled=0,t.test_state='STALE'"
            + " where n.cluster_id=? and n.retired_at is not null and t.enabled=1",
        c);
    if (!cfg.mock() && !nodes.isEmpty())
      metrics.sample(
          c,
          "cluster",
          "online_pct",
          100d * nodes.stream().filter(n -> n.b("alive")).count() / nodes.size(),
          "",
          at,
          interval * 1000);
    boolean ok = nodes.stream().allMatch(n -> n.b("alive"));
    db.save(
        c,
        "health",
        j(
            "lastSuccessAt",
            iso(at),
            "interval",
            interval,
            "status",
            ok ? "ONLINE" : nodes.stream().noneMatch(n -> n.b("alive")) ? "OFFLINE" : "PARTIAL"));
    List<J> disks =
        nodes.stream()
            .filter(r -> r.containsKey("totalBytes") && r.containsKey("freeBytes"))
            .toList();
    if (!disks.isEmpty()) {
      long total = disks.stream().mapToLong(r -> r.n("totalBytes")).sum(),
          free = disks.stream().mapToLong(r -> r.n("freeBytes")).sum();
      db.run(
          "replace into storage_sample values(?, 'cluster',?,?,?,?,null,null,null,?,?,?)",
          c,
          ts(at),
          total,
          total - free,
          free,
          ok && disks.size() == nodes.stream().filter(r -> r.s("kind").equals("BE")).count()
              ? "OK"
              : "PARTIAL",
          hash(
              json(
                  disks.stream()
                      .map(n -> n.s("engineId") + ":" + n.n("totalBytes"))
                      .sorted()
                      .toList())),
          "SHOW BACKENDS");
    }
  }

  void machines(String c, List<J> nodes, Properties props, J data, long interval) throws Exception {
    Map<String, J> targets = new LinkedHashMap<>();
    for (J row : data.list("hosts")) targets.put("SSH " + row.s("address"), row);
    Set<String> endpoints = new LinkedHashSet<>();
    for (J n : nodes) endpoints.add(props.getProperty("machine." + n.s("host"), ""));
    boolean missing = endpoints.remove("");
    if (endpoints.isEmpty()) throw fail(422, "NO_HOST_MAPPING");
    J all = j();
    String failure = null;
    for (J r :
        Sources.parallel(
            endpoints.stream().map(e -> j("address", e)).toList(),
            entry -> {
              String k = entry.s("address");
              try {
                J value =
                    targets.containsKey(k)
                        ? SshMetrics.sample(cfg, targets.get(k))
                        : k.equals("LOCAL")
                            ? HostMetrics.local()
                            : HostMetrics.exported(sr.fetch(k, "/metrics", null));
                return entry.with("stats", value);
              } catch (Exception e) {
                return entry.with("reason", targets.containsKey(k) ? Sources.sshCode(e) : error(e));
              }
            })) {
      if (r.containsKey("reason")) failure = r.s("reason");
      else all.with(r.s("address"), r.obj("stats"));
    }
    if (!all.isEmpty()) {
      J values =
          HostMetrics.record(c, nodes, props, metrics, interval, all, !missing && failure == null);
      if (!values.isEmpty()) governance.resources(c, values);
    }
    if (failure != null) throw fail(422, failure);
    if (missing) throw fail(422, "HOST_PARTIAL");
  }

  Map<String, J> scrape(String c, List<J> nodes, Properties props, J cluster) {
    Map<String, String> bodies = new ConcurrentHashMap<>();
    long interval = cluster.obj("policy").n("scrapeSec", 15) * 1000;
    Sources.parallel(
        nodes,
        n -> {
          String addr = props.getProperty(n.s("kind").toLowerCase() + "." + n.s("host"));
          if (addr == null || !n.b("alive")) {
            mark(c, "metrics", n.s("id"), "NO_APPROVED_ENDPOINT");
            return true;
          }
          probe(
              c,
              "metrics",
              n.s("id"),
              () -> {
                String target =
                    props instanceof WebMonitor.Account
                            || props.containsKey("override." + Sources.endpoint(n))
                        ? WebMonitor.destination(addr, cfg, false)
                        : addr;
                String text = sr.fetch(target, "/metrics", null);
                check(NodeRoutes.validBody(text, n.s("kind")), 422, "WRONG_METRICS");
                bodies.put(n.s("id"), text);
              });
          return true;
        });
    long at = now();
    return db.atomic(
        () -> {
          var tracked =
              nodes.stream()
                  .filter(n -> props.containsKey(n.s("kind").toLowerCase() + "." + n.s("host")))
                  .toList();
          var readings = EngineMetrics.collect(metrics, c, tracked, bodies, at, interval);
          J rates = j();
          Set<String> kinds = new HashSet<>();
          int count = 0, validTotals = 0;
          for (String key : Metrics.sources.keySet()) {
            String kind = in(key, "connections", "read_qps") ? "FE" : "BE";
            List<J> values = new ArrayList<>();
            int expected = 0;
            for (J n : nodes)
              if (kind.equals(n.s("kind"))) {
                expected++;
                String text = bodies.getOrDefault(n.s("id"), "");
                Double v;
                if (key.equals("connections")) {
                  count++;
                  var sample = Metrics.connections(text);
                  v = sample.value();
                  if (v != null) {
                    validTotals++;
                    kinds.add(sample.source());
                  }
                  boolean p95 = readings.getOrDefault(n.s("id"), j()).containsKey("fe_p95_ms");
                  rates.with(n.s("id"), j("connection", sample.source(), "p95", p95));
                  mark(
                      c,
                      "connection_total",
                      n.s("id"),
                      v != null
                          ? null
                          : !tracked.contains(n)
                              ? "NO_APPROVED_ENDPOINT"
                              : text.isBlank() ? "NO_EVIDENCE" : "NO_CONNECTION_SAMPLE");
                } else v = Metrics.read(text, key, "counter");
                if (v != null)
                  values.add(metrics.sample(c, n.s("id"), key, v, n.s("startedAt"), at, interval));
              }
            if (expected > 0) metrics.aggregate(c, key, values, expected, at);
          }
          rates.with(
              "cluster",
              j(
                  "connection",
                  kinds.isEmpty()
                      ? "UNKNOWN"
                      : kinds.size() == 1 ? kinds.iterator().next() : "MIXED",
                  "partial",
                  validTotals < count));
          db.save(c, "collection.rates", rates);
          for (J n : nodes)
            if (n.s("kind").equals("FE") && n.s("role").equals("LEADER")) {
              var scores =
                  new EngineMetrics(bodies.getOrDefault(n.s("id"), ""))
                      .parts("starrocks_fe_tablet_max_compaction_score", "backend");
              for (J be : nodes)
                if (be.s("kind").equals("BE")) {
                  Double score = scores.get(be.s("host") + ":" + be.s("servicePort"));
                  if (score != null) {
                    metrics.sample(c, be.s("id"), "compaction_score", score, "", at, interval);
                    readings
                        .computeIfAbsent(be.s("id"), key -> j())
                        .with("compaction_score", score);
                  }
                }
            }
          return readings;
        });
  }
}

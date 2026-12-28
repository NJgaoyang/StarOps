package com.starops;

import static com.starops.J.*;

import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

@Component
class Lab implements Simulation {
  @Autowired Db db;
  @Autowired Cluster cluster;
  @Autowired Metrics metrics;
  @Autowired Queries queries;
  @Lazy @Autowired PollScheduler scheduler;
  @Autowired Governance governance;

  @Override
  public void initialize() {
    if (db.count("select count(*) from sr_cluster") > 0) return;
    db.atomic(
        () -> {
          for (int i = 1; i <= 2; i++) {
            String c =
                cluster.add(
                    j(
                        "clusterKey",
                        "demo" + i,
                        "name",
                        i == 1 ? "华东分析集群 · 合成" : "测试集群 · 合成",
                        "environment",
                        "MOCK",
                        "deployment",
                        "LAB",
                        "timezone",
                        "Asia/Shanghai",
                        "seedAddresses",
                        List.of("mock"),
                        "metricMode",
                        "DIRECT",
                        "policy",
                        j("opsEnabled", true, "minHealthyReplicas", 2)));
            db.run("insert into secret_binding values(null,?,'SSH','lab','mock',1,1,now(3))", c);
            db.run(
                "insert into maintenance_window values(null,?,'mock',1,?,now(3),now(3)+interval 30"
                    + " day,'APPROVED','fixture',1,now(3))",
                c,
                json(j("actions", List.of("STOP", "RESTART"))));
            List<J> nodes = new ArrayList<>();
            int fe = i == 1 ? 3 : 1;
            for (int k = 0; k < (i == 1 ? 9 : 4); k++) {
              String kind = k < fe ? "FE" : "BE", name = kind + "-" + (1 + (k < fe ? k : k - fe));
              nodes.add(
                  j(
                      "name",
                      name,
                      "host",
                      "10.20." + i + "." + (10 + k),
                      "kind",
                      kind,
                      "engineId",
                      name,
                      "engineVersion",
                      "3.3.22-lab",
                      "servicePort",
                      k < fe ? 9010 : 9050,
                      "httpPort",
                      k < fe ? 8030 : 8040,
                      "queryPort",
                      k < fe ? 9030 : null,
                      "role",
                      k == 0 ? "LEADER" : k < fe ? "FOLLOWER" : "BACKEND",
                      "alive",
                      true,
                      "startedAt",
                      iso(now() - 86400000L * (k + 1)),
                      "lastHeartbeat",
                      time(),
                      "cpuPct",
                      k == 4 ? 92 : 20 + k * 4,
                      "memPct",
                      36 + k * 4,
                      "diskPct",
                      k < fe ? null : 45 + k * 3,
                      "totalBytes",
                      k < fe ? null : 1000000000000L,
                      "freeBytes",
                      k < fe ? null : 10000000000L * (55 - k * 3),
                      "fingerprint",
                      "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(hash(name))));
            }
            scheduler.topology(c, nodes, 15);
            List<J> tablets = new ArrayList<>();
            for (int k = fe; k < nodes.size(); k += 3)
              tablets.add(
                  j(
                      "members",
                      nodes.subList(k, k + 3).stream().map(n -> n.s("id")).toList(),
                      "mode",
                      "MAJORITY",
                      "replicas",
                      3));
            db.save(c, "replicas", j("tablets", tablets));
            J texts = j();
            for (int k = 0; k < 16; k++) {
              long duration = k == 0 ? 5000 : k == 1 ? 7000 : k == 2 ? 9000 : 110 * k;
              String sql =
                  "SELECT region, SUM(amount) FROM dwd.orders WHERE shop_id = "
                      + (10 + k)
                      + " GROUP BY region";
              String qid = UUID.randomUUID().toString();
              String state = k == 2 ? "FAILED" : k == 15 ? "RUNNING" : "SUCCESS";
              queries.event(
                  c,
                  j(
                      "queryId",
                      qid,
                      "feNodeId",
                      nodes.getFirst().s("id"),
                      "state",
                      state,
                      "origin",
                      "AUDIT",
                      "account",
                      k < 5 ? "analyst" : "batch",
                      "database",
                      "dwd",
                      "refs",
                      k == 7 ? List.of("dwd", "ads") : List.of("dwd"),
                      "sql",
                      sql,
                      "startedAt",
                      iso(now() - 60000 - k * 12000),
                      "durationMs",
                      k == 15 ? null : duration,
                      "scanBytes",
                      2345678901L,
                      "finishedAt",
                      k == 15 ? null : iso(now() - 60000 - k * 12000 + duration)));
              String id =
                  db.need("select id from query_exec where cluster_id=? and query_id=?", c, qid)
                      .s("id");
              texts.put(id, sql);
              if (k < 2)
                queries.savePlan(
                    c,
                    id,
                    Queries.parsePlan(
                        "Fragment 0\n"
                            + "RESULT_SINK(id=0)\n"
                            + " └─AGGREGATE(id=1)\n"
                            + "   └─OLAP_SCAN(id=2)\n"
                            + "      Rows: 78000"));
            }
            db.save(c, "texts", texts);
            db.save(
                c,
                "storage",
                j(
                    "tables",
                    List.of(
                        j(
                            "id",
                            "1",
                            "name",
                            "orders",
                            "database",
                            "dwd",
                            "dataBytes",
                            9000000000L,
                            "replicaBytes",
                            27000000000L,
                            "partitionCount",
                            1,
                            "tabletCount",
                            12,
                            "replicaCount",
                            36,
                            "asOf",
                            time())),
                    "parts",
                    j(
                        "1",
                        List.of(
                            j(
                                "id",
                                "101",
                                "name",
                                "p202612",
                                "dataBytes",
                                9000000000L,
                                "replicas",
                                3,
                                "tablets",
                                12,
                                "asOf",
                                time())))));
            db.run(
                "insert into workload"
                    + " values(null,?,'mv',?,'dwd','sales_daily',null,'SUCCESS',now(3),now(3),null,null,?,null,now(3))",
                c,
                hash("mv"),
                json(
                    j(
                        "name",
                        "sales_daily",
                        "baseTables",
                        List.of("dwd.orders"),
                        "schedule",
                        "每天 01:00",
                        "definitionMasked",
                        "SELECT region, SUM(amount) FROM dwd.orders GROUP BY region",
                        "canRefresh",
                        true)));
            db.run(
                "insert into workload"
                    + " values(null,?,'load',?,'dwd','orders','orders_import','FAILED',now(3),now(3),null,null,?,null,now(3))",
                c,
                hash("load"),
                json(
                    j(
                        "label",
                        "orders_import",
                        "table",
                        "orders",
                        "type",
                        "BROKER",
                        "errorMasked",
                        "来源文件校验未通过",
                        "advice",
                        "核对模拟文件后重试",
                        "canRetry",
                        true)));
            governance.open(c, governance.rules(c).getFirst(), "BE-2", 92);
            seed(c, 244);
          }
          return null;
        });
  }

  void seed(String c, int count) {
    long at = now();
    int index = 0;
    J current = j();
    for (String key : Metrics.eight) {
      long id = metrics.series(c, "cluster", key);
      double base = new double[] {348, 88400000, 35, 7510000, 276, 590, 36, 55}[index++];
      for (int n = count - 1; n >= 0; n--) {
        long stamp = at - 15000 * n;
        double v =
            base
                * (1
                    + .12 * Math.sin(stamp / 60000d + index)
                    + .09 * Math.sin(stamp / 33000d)
                    + RNG.nextDouble() * .14);
        if (n == 0 && in(key, "cpu_pct", "mem_pct")) current.with(key, v);
        metrics.point(
            id,
            stamp,
            j(
                "value",
                v,
                "ms",
                15000,
                "delta",
                Metrics.primary.contains(key) ? v * 15 : null,
                "quality",
                "OK"));
      }
    }
    governance.resources(c, current);
  }

  public void poll(String c) {
    db.atomic(
        () -> {
          var nodes =
              db
                  .rows(
                      "select facts_json facts,alive_state state from sr_node where cluster_id=?"
                          + " and retired_at is null order by id for update",
                      c)
                  .stream()
                  .map(
                      r ->
                          r.obj("facts")
                              .with(
                                  "alive", r.s("state").equals("ONLINE"), "lastHeartbeat", time()))
                  .toList();
          if (nodes.isEmpty()) return null;
          scheduler.topology(c, nodes, 15);
          scheduler.mark(c, "topology", "cluster", null);
          if (nodes.stream().allMatch(n -> n.b("alive"))) seed(c, 1);
          governance.topology(c, nodes);
          governance.evaluate(c);
          return null;
        });
  }

  public void perform(String c, J s) {
    String phase = s.s("phase");
    if (in(phase, "START", "STOP")) {
      boolean start = phase.equals("START");
      J n =
          db.need(
              "select facts_json f,alive_state state from sr_node where id=? and cluster_id=? for"
                  + " update",
              s.s("nodeId"),
              c);
      J facts = n.obj("f");
      if (start && n.s("state").equals("ONLINE")) return;
      if (start) facts.with("startedAt", time());
      db.run(
          "update sr_node set alive_state=?,last_start=?,facts_json=? where id=?",
          start ? "ONLINE" : "OFFLINE",
          ts(ms(facts.s("startedAt"))),
          json(facts.with("alive", start)),
          s.s("nodeId"));
      long alive =
          db.count("select count(*) from sr_node where cluster_id=? and alive_state='ONLINE'", c);
      db.save(
          c,
          "health",
          db.doc(c, "health")
              .with(
                  "status",
                  alive == 0
                      ? "OFFLINE"
                      : alive == db.count("select count(*) from sr_node where cluster_id=?", c)
                          ? "ONLINE"
                          : "PARTIAL"));
    }
    if (in(phase, "SUBMIT", "VERIFY_RESULT"))
      db.run(
          "update workload set"
              + " state_code=?,detail_masked=json_set(detail_masked,'$.canRetry',false) where"
              + " cluster_id=? and id=?",
          phase.equals("SUBMIT") ? "RUNNING" : "SUCCESS",
          c,
          s.s("resourceId"));
  }

  public List<J> logs(String c, String id) {
    return List.of(
        j("at", time(), "level", "INFO", "message", "合成样本 · 节点 " + id + " 心跳已接收"),
        j("at", time(), "level", "WARN", "message", "合成样本 · 等待下一次副本检查"));
  }

  @Autowired Settings cfg;
  @Lazy @Autowired Operations ops;
  @Autowired Monitor monitor;

  @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 700)
  void work() {
    if (cfg.cli() || !cfg.mock()) return;
    for (J r :
        db.rows(
            "select id,cluster_id c from op_task where state_code in"
                + " ('QUEUED','RUNNING','PAUSING','CANCELLING') and next_due<=now(3) limit 8"))
      db.atomic(
          () -> {
            advance(r.s("c"), r.s("id"));
            return null;
          });
  }

  void advance(String c, String id) {
    J g = ops.guard(c);
    if (!g.s("tid").equals(id)) return;
    J t = db.need(ops.taskCols + " and t.id=? for update", c, id), p = t.obj("params");
    if (t.n("epoch") != g.n("epoch")
        || !in(t.s("state"), "QUEUED", "RUNNING", "PAUSING", "CANCELLING")) return;
    J step =
        db.one(
            "select id,before_json data from op_step where task_id=? and seq_no=? and"
                + " state_code='PLANNED' for update",
            id,
            t.n("seq"));
    if (step == null) {
      ops.finish(c, t, "SUCCEEDED");
      return;
    }
    J s = step.obj("data");
    String phase = s.s("phase");
    boolean boundary =
        in(phase, "DRAIN", "SUBMIT", "NOOP")
            || phase.equals("START") && p.s("action").equals("START")
            || phase.equals("STOP");
    if (t.s("state").equals("CANCELLING") && boundary) {
      ops.finish(c, t, t.n("completedSteps") == 0 ? "CANCELLED" : "PARTIAL");
      return;
    }
    boolean authorized =
        db.count(
                    "select count(*) from app_user where id=? and enabled=1 and auth_version=?",
                    t.s("uid"),
                    p.n("authVersion"))
                == 1
            && cluster.get(c).n("version") == p.n("config");
    if (ops.windowed(p))
      authorized &=
          db.count(
                  "select count(*) from maintenance_window where id=? and cluster_id=? and"
                      + " revision_no=? and actor_id=? and approval_state='APPROVED' and"
                      + " begins_at<=now(3) and expires_at>now(3)",
                  p.s("maintenanceWindowId"),
                  c,
                  p.n("windowRevision"),
                  t.s("uid"))
              == 1;
    if (!authorized || boundary && t.s("state").equals("PAUSING")) {
      db.run("update op_task set state_code='PAUSED',version_no=version_no+1 where id=?", id);
      ops.event(c, id, "PAUSED", authorized ? "安全边界暂停" : "授权、配置或窗口发生变化");
      return;
    }
    J fault = db.doc(c, "injection");
    if (phase.equals("DRAIN") && (fault.b("trafficUnknown") || fault.b("mountMissing"))) {
      db.run(
          "update op_task set"
              + " state_code='PAUSED',failure_code='DRAIN_UNVERIFIED',version_no=version_no+1 where"
              + " id=?",
          id);
      ops.event(c, id, "PAUSED", "无法核验切流或挂载");
      return;
    }
    if (phase.equals("DRAIN") && fault.b("busy")) {
      J wait = db.doc(c, "drain." + id);
      if (wait.isEmpty()) wait = db.save(c, "drain." + id, j("at", now()));
      if (now() - wait.n("at") < p.n("drainTimeoutSec", 60) * 1000) return;
      db.run(
          "update op_task set"
              + " state_code='PAUSED',failure_code='DRAIN_TIMEOUT',version_no=version_no+1 where"
              + " id=?",
          id);
      ops.event(c, id, "PAUSED", "排空超时，未下发信号");
      db.save(c, "drain." + id, j());
      return;
    }
    if (phase.equals("VERIFY")
        && (!monitor.node(c, s.s("nodeId")).b("alive")
            || fault.b("unhealthy")
            || fault.b("journalLag")
            || fault.b("noLeader")
            || fault.b("replicaLoss"))) {
      db.run(
          "update op_task set state_code='PAUSED',failure_code='HEALTH',version_no=version_no+1"
              + " where id=?",
          id);
      ops.event(c, id, "PAUSED", "恢复核验未通过");
      return;
    }
    perform(c, s.with("resourceId", p.get("resourceId")));
    if (fault.b("disconnect") && in(phase, "STOP", "START")) {
      db.run("update op_step set state_code='UNKNOWN',started_at=now(3) where id=?", step.s("id"));
      db.run(
          "update op_task set"
              + " state_code='NEEDS_REVIEW',failure_code='LOST_ACK',version_no=version_no+1 where"
              + " id=?",
          id);
      db.run("update cluster_guard set guard_state='REVIEW' where cluster_id=?", c);
      ops.event(c, id, "NEEDS_REVIEW", "回执丢失，冻结后续操作并保留互斥");
      return;
    }
    db.run(
        "update op_step set started_at=now(3),ended_at=now(3),state_code=? where id=?",
        phase.equals("NOOP") ? "NOOP" : "VERIFIED",
        step.s("id"));
    db.run(
        "update op_task set"
            + " started_at=coalesce(started_at,now(3)),state_code=if(state_code='QUEUED','RUNNING',state_code),completed_steps=completed_steps+1,current_seq=current_seq+1,version_no=version_no+1,next_due=now(3)+interval"
            + " 500000 microsecond where id=? and epoch_no=?",
        id,
        g.n("epoch"));
    ops.event(c, id, phase, "合成环境 · " + s.s("target") + " · " + phase + " 已核验");
  }
}

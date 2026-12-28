package com.starops;

import static com.starops.J.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;

@EnabledIfEnvironmentVariable(named = "STAROPS_IT", matches = "1")
class FixtureIT {
  final Settings cfg = new Settings(false, "", "LIVE", "", "/nonexistent", false, false, true);
  Db db;

  @BeforeEach
  void open() {
    var ds =
        new DriverManagerDataSource(
            "jdbc:mysql://127.0.0.1:13384/starops_fixture?connectionTimeZone=Asia/Shanghai&allowPublicKeyRetrieval=true&sslMode=DISABLED",
            "root",
            System.getenv("MYSQL_PWD"));
    db =
        new Db(new JdbcTemplate(ds), new TransactionTemplate(new DataSourceTransactionManager(ds)));
    assertEquals(
        9, db.count("select count(*) from sr_node where cluster_id=1 and retired_at is null"));
  }

  void rollback(Runnable test) {
    db.tx.executeWithoutResult(
        tx -> {
          tx.setRollbackOnly();
          test.run();
        });
  }

  @Test
  void sameIpChangedIdentity() {
    rollback(
        () -> {
          var poll = new PollScheduler();
          poll.db = db;
          poll.cfg = cfg;
          var nodes =
              db
                  .rows("select facts_json facts from sr_node where cluster_id=1 order by id")
                  .stream()
                  .map(n -> n.obj("facts"))
                  .toList();
          for (J n : nodes) n.keySet().removeAll(List.of("cpuPct", "memPct", "diskPct"));
          poll.topology("1", nodes, 15);
          poll.topology("1", nodes, 15);
          assertEquals(9, db.count("select count(*) from sr_node where cluster_id=1"));
          J be = nodes.get(3);
          String prior = be.s("id");
          db.run(
              "insert into ssh_target select"
                  + " null,cluster_id,4,ssh_host,ssh_port,ssh_user,auth_mode,secret_id,host_key_sha256,service_template,install_dir,timeout_sec,test_state,tested_at,enabled,version_no"
                  + " from ssh_target where node_id=1");
          be.with("engineId", "new-identity");
          poll.topology("1", nodes, 15);
          assertNotEquals(prior, be.s("id"));
          assertEquals(
              1,
              db.count(
                  "select count(*) from ssh_target where node_id=4 and enabled=0 and"
                      + " test_state='STALE'"));
          assertEquals(
              "PENDING",
              db.need("select approval_state a from sr_node where id=?", be.s("id")).s("a"));
          assertEquals(
              1,
              db.count(
                  "select count(*) from sr_node where id=? and retired_at is not null", prior));
          System.out.println(
              "T07 SR01 duplicate discovery stable, same address and new BE identity pending, old"
                  + " retired");
        });
  }

  @Test
  void queryScopeMatchesExistingMaskedStatements() {
    String from = " from (select ? sql_masked, ? sql_class) q where 1=1";
    for (String text : List.of("SELECT 1", "select 'ok' ;", "select @@version_comment limit 1")) {
      String sql = Queries.mask(text);
      assertEquals(
          0, db.count("select count(*)" + from + SqlSource.predicate(j()), sql, "BUSINESS"));
      assertEquals(
          "PROBE",
          db.need("select " + SqlSource.DISPLAY + " label" + from, sql, "BUSINESS").s("label"));
      assertEquals(
          "COLLECTOR",
          db.need("select " + SqlSource.DISPLAY + " label" + from, sql, "COLLECTOR").s("label"));
    }
    for (String sql :
        Arrays.asList(null, "select ? from t", "SELECT COUNT(?) FROM t", "select ? as ok"))
      assertEquals(
          1, db.count("select count(*)" + from + SqlSource.predicate(j()), sql, "BUSINESS"));
    for (String sql :
        List.of(
            "INSERT INTO t VALUES (?)", "update t set v=?", "DELETE FROM t", "truncate table t"))
      assertEquals(
          1,
          db.count(
              "select count(*)" + from + SqlSource.predicate(j("sqlScope", "DML")),
              sql,
              "BUSINESS"));
  }

  @Test
  void terminalWinsAndScopeIsComplete() {
    rollback(
        () -> {
          var queries = new Queries(db, cfg);
          var q =
              j(
                  "queryId",
                  token(),
                  "origin",
                  "AUDIT",
                  "startedAt",
                  time(),
                  "sql",
                  "select 23",
                  "durationMs",
                  5000,
                  "state",
                  "SUCCESS",
                  "feNodeId",
                  "1",
                  "refs",
                  List.of("dwd", "other"));
          queries.event("1", q);
          queries.event("1", q.copy().with("state", "RUNNING", "origin", "PROC", "feNodeId", "2"));
          var r =
              db.need(
                  "select id,source_flags flags,state_code s from query_exec where query_id=?",
                  q.s("queryId"));
          assertEquals("SUCCESS", r.s("s"));
          assertEquals(
              2, db.count("select count(*) from query_node_link where execution_id=?", r.s("id")));
          var grant = j("scopeMode", "DB", "values", List.of("dwd"));
          assertFalse(Queries.allowed(grant, r));
          assertTrue(Queries.allowed(grant.with("values", List.of("dwd", "other")), r));
          System.out.println(
              "T06 T17 SR11 terminal first, two FEs, one execution, both node links, cross-db scope"
                  + " enforced");
        });
  }

  @Test
  void hysteresis() {
    rollback(
        () -> {
          var g = new Governance();
          g.cfg = cfg;
          g.db = db;
          g.notify = new Notifications(db, cfg);
          String key = "eval.1.cpuPct";
          Runnable advance = () -> db.save("1", key, db.doc("1", key).with("since", now() - 70000));
          java.util.function.Consumer<Integer> cpu =
              v -> {
                db.run(
                    "update sr_node set"
                        + " facts_json=json_set(facts_json,'$.name','controlledCPU','$.cpuPct',?)"
                        + " where id=1",
                    v);
                g.evaluate("1");
              };
          cpu.accept(99);
          advance.run();
          cpu.accept(99);
          cpu.accept(99);
          assertEquals(
              1, db.count("select count(*) from alert_incident where object_key='controlledCPU'"));
          String id =
              db.need("select id from alert_incident where object_key='controlledCPU'").s("id");
          g.transition("1", id, "ACK", "seen", "1", 1);
          cpu.accept(86);
          advance.run();
          cpu.accept(86);
          assertEquals("ACKED", g.incident("1", id).s("state"));
          cpu.accept(3);
          advance.run();
          db.run("update sr_node set facts_json=json_remove(facts_json,'$.cpuPct') where id=1");
          g.evaluate("1");
          cpu.accept(4);
          assertEquals("ACKED", g.incident("1", id).s("state"));
          advance.run();
          cpu.accept(4);
          var closed = g.incident("1", id);
          assertEquals("CLOSED", closed.s("state"));
          g.transition("1", id, "REOPEN", "again", "1", closed.n("version"));
          var reopened = g.incident("1", id);
          assertEquals("OPEN", reopened.s("state"));
          assertEquals(4, reopened.list("history").size());
          assertEquals("admin", reopened.list("history").getLast().s("actor"));
          System.out.println(
              "T22 T53 CPU duration, repeated high, ACK, hold, missing, recovery, REOPEN and actor"
                  + " OK (advanced since timestamps)");
        });
  }

  @Test
  void countersAndRollup() {
    rollback(
        () -> {
          var m = new Metrics(db, cfg);
          String c = "1", k = "read_qps";
          long t = now() / 900000 * 900000 - 7200000;
          m.sample(c, "simA", k, 0, "a", t, 15000);
          m.sample(c, "simB", k, 20, "b", t, 15000);
          var next = new Metrics(db, cfg);
          var ok = next.sample(c, "simA", k, 450, "a", t + 15000, 15000);
          assertEquals(30, ok.num("value"));
          assertEquals("RESET", next.sample(c, "simA", k, 3, "aa", t + 30000, 15000).s("quality"));
          assertEquals("GAP", next.sample(c, "simB", k, 30, "b", t + 75000, 15000).s("quality"));
          next.aggregate(c, k, List.of(ok), 2, t + 15000);
          var rows = next.buckets(c, "cluster", k, t, t + 60000, 15000);
          assertEquals(
              "PARTIAL",
              Metrics.points(rows, t, t + 60000, 15000, 15000, true).get(1).s("quality"));
          var h = new History(db, cfg);
          long sid = m.series(c, "simA", k);
          for (int pass = 0; pass < 3; pass++) {
            if (pass == 2)
              next.point(
                  sid, t + 45000, j("value", 10, "delta", 150, "quality", "OK", "ms", 15000));
            h.aggregate(c, 60, t, t + 900000);
            h.aggregate(c, 900, t, t + 900000);
            for (int step : List.of(60, 900)) {
              var r =
                  db.need(
                      "select delta_sum d from metric_point where series_id=? and step_sec=? and"
                          + " bucket_at=?",
                      sid,
                      step,
                      ts(t));
              assertEquals(pass == 2 ? 600 : 450, r.num("d"));
            }
          }
          System.out.println(
              "T10 T70 restored counter in another sampler, RESET, 4 missed polls GAP, partial"
                  + " coverage, 60/900s idempotent sums 450/450/600");
        });
  }

  @Test
  void concurrentSources() {
    rollback(
        () -> {
          String c = "1";
          var queries = new Queries(db, cfg);
          long t = now() / 15000 * 15000 - 10800000;
          var m = new Metrics(db, cfg);
          assertTrue(m.buckets(c, "cluster", "write_qps", t, t + 15000, 15000).isEmpty());
          for (int i = 0; i < 45; i++)
            db.run(
                "insert ignore into io_event"
                    + " values(null,?,?,'CLIENT','ATTEMPT',?,null,null,'SENT',now(3))",
                c,
                hash("fixture-test" + i),
                ts(t + i));
          String time = Queries.dateLiteral(t + 1000, java.time.ZoneOffset.UTC);
          List<J> jobs = new ArrayList<>();
          for (int i = 1; i <= 30; i++)
            jobs.add(
                j(
                    "id",
                    "" + i,
                    "db_name",
                    "verify",
                    "table_name",
                    "orders",
                    "state",
                    "FINISHED",
                    "type",
                    "STREAM_LOAD",
                    "create_time_ms",
                    time,
                    "end_time_ms",
                    time,
                    "num_load_bytes",
                    5000000,
                    "txn_id",
                    i,
                    "label",
                    "import" + i));
          jobs.add(jobs.getFirst());
          queries.workloads(c, "stream", jobs, java.time.ZoneOffset.UTC, true);
          for (var e :
              Map.of("write_qps", 3, "successful_batches", 2, "write_Bps", 10000000).entrySet()) {
            J row = m.buckets(c, "cluster", e.getKey(), t, t + 15000, 15000).getFirst();
            assertEquals(e.getValue().doubleValue(), row.num("val"));
            assertEquals(e.getValue() * 15, row.num("amount"));
          }
          System.out.println(
              "T11 missing source empty; 45 attempts 30 x 5 MB successes + 1 duplicate -> 3/s, 2/s,"
                  + " 10 MB/s, 150 MB");
        });
  }

  @Test
  void storageTopologyAndOffline() {
    rollback(
        () -> {
          Monitor mon = new Monitor();
          mon.db = db;
          mon.cluster = new Cluster(db, cfg, null);
          mon.gov = new Governance();
          mon.gov.db = db;
          long at = now() + 90000;
          for (int i = 0; i < 3; i++) {
            db.run(
                "replace into storage_sample"
                    + " values(1,'cluster',?,1000,?,?,null,null,null,'OK',?,'SHOW BACKENDS')",
                ts(at + (i == 0 ? -86400000 : i * 1000)),
                200 + i * 50,
                800 - i * 50,
                hash(i == 2 ? "new" : "prior"));
            if (i == 1) assertEquals(50, mon.capacity("1").n("growth24hBytes"));
          }
          assertFalse(mon.capacity("1").containsKey("growth24hBytes"));
          db.save(
              "1",
              "health",
              j("status", "OFFLINE", "interval", 15, "lastSuccessAt", iso(now() - 900000)));
          assertEquals("STALE", mon.capacity("1").s("quality"));
          var inv = mon.inventory("1");
          assertEquals(9, inv.size());
          assertTrue(
              inv.stream().allMatch(x -> !x.containsKey("cpuPct") && !x.containsKey("alive")));
          assertTrue(
              Metrics.points(
                      List.of(j("idx", 0, "val", 5, "duration", 15000)),
                      at,
                      at + 60000,
                      15000,
                      15000,
                      false)
                  .stream()
                  .skip(1)
                  .allMatch(p -> p.s("quality").equals("GAP") && !p.containsKey("value")));
          System.out.println(
              "T08 T43 same topology growth +50, changed topology no delta, stale capacity and"
                  + " retained 9 inventory, no false zeros");
        });
  }

  @Test
  void lostWorker() {
    rollback(
        () -> {
          var ops = new Operations();
          ops.db = db;
          ops.cfg = cfg;
          var worker = new RemoteWorker();
          worker.db = db;
          worker.ops = ops;
          db.run(
              "update cluster_guard set task_id=1,guard_state='HELD',epoch_no=(select epoch_no from"
                  + " op_task where id=1) where cluster_id=1");
          db.run(
              "update op_task set"
                  + " current_seq=2,state_code='RUNNING',lease_owner='lost',lease_until=now()-interval"
                  + " 1 second,ended_at=null where id=1");
          db.run(
              "update op_step set state_code='DISPATCHING',ended_at=null where task_id=1 and"
                  + " seq_no=2");
          assertNull(worker.claim("1", "1"));
          assertEquals(
              1,
              db.count(
                  "select count(*) from op_task where id=1 and state_code='NEEDS_REVIEW' and"
                      + " lease_owner is null and lease_until is null"));
          assertEquals(
              1,
              db.count(
                  "select count(*) from cluster_guard where task_id=1 and guard_state='REVIEW'"));
          assertNull(worker.claim("1", "1"));
          assertEquals(
              1,
              db.count(
                  "select count(*) from op_step where task_id=1 and seq_no=2 and"
                      + " state_code='UNKNOWN'"));
          System.out.println(
              "T34 expired STOP lease, new worker holds REVIEW lock, old lease cleared, no replay");
        });
  }

  @Test
  void metricWindow() {
    rollback(
        () -> {
          var h = org.mockito.Mockito.mock(jakarta.servlet.http.HttpServletRequest.class);
          org.mockito.Mockito.when(h.getRequestURI()).thenReturn("/api/v1/clusters/1/metrics");
          org.mockito.Mockito.when(h.getMethod()).thenReturn("GET");
          var x = new Request(h, null);
          x.c = "1";
          long t = now() / 15000 * 15000 - 14400000;
          x.p = j("from", iso(t), "to", iso(t + 60000), "stepSec", 15);
          var m = new Metrics(db, cfg);
          db.save("1", "health", j("interval", 15));
          for (String k : Metrics.primary) {
            long id = m.series("1", "cluster", k);
            int scale = k.endsWith("Bps") ? 1000000 : 1;
            for (int i = -4; i < 4; i++) {
              int v = Math.max(0, i + 1) * scale;
              m.point(
                  id, t + i * 15000, j("value", v, "delta", v * 15, "quality", "OK", "ms", 15000));
            }
            J r = m.series(x, k, "cluster"), s = r.obj("summary");
            assertEquals(4 * scale, s.num("current"));
            assertEquals(2.5 * scale, s.num("average"));
            assertEquals(4 * scale, s.num("max"));
            assertEquals(scale, s.num("min"));
            assertEquals(150 * scale, s.num("total"));
            assertEquals(
                k.endsWith("Bps") ? "B" : k.equals("read_qps") ? "query" : "request",
                s.s("totalUnit"));
            assertFalse(r.containsKey("previous"));
            assertFalse(s.containsKey("comparisonPct"));
          }
          System.out.println(
              "T13 T40 T42 four 15s buckets x four counters: 4/2.5/1/4, totals 150 queries, 150"
                  + " requests, 150 MB each");
        });
  }

  @Test
  void maintenanceSilencesOnlyNormalDelivery() {
    rollback(
        () -> {
          var notify =
              new Notifications(
                  db, new Settings(false, "", "LIVE", "", "/nonexistent", true, false, true));
          db.save(
              "1",
              "ding",
              j(
                  "enabled",
                  true,
                  "version",
                  999,
                  "secretConfigured",
                  true,
                  "levels",
                  List.of("WARNING", "RECOVERY"),
                  "topics",
                  List.of("OP_RESULT", "RESOURCE")));
          db.save("1", "silence", j("from", now() - 100, "to", now() + 60000));
          String suppressed =
              notify.enqueue("1", "RESOURCE", "test-muted", "WARNING", "muted", false);
          assertEquals(List.of("RESOURCE"), notify.config("1").strings("topics"));
          assertThrows(
              Fault.class,
              () -> notify.enqueue("1", "OP_RESULT", "test-task", "WARNING", "task", false));
          db.save("1", "silence", j());
          String recovery =
              notify.enqueue("1", "RESOURCE", "test-recovery", "RECOVERY", "recovery", false);
          assertEquals(
              "维护期通知静默",
              db.need(
                      "select last_error reason from notify_outbox where id=? and"
                          + " state_code='SKIPPED'",
                      suppressed)
                  .s("reason"));
          assertEquals(
              "PENDING",
              db.need("select state_code state from notify_outbox where id=?", recovery)
                  .s("state"));
        });
  }

  @Test
  void optionalSourceCounters() {
    rollback(
        () -> {
          var p = new PollScheduler();
          p.db = db;
          p.cfg = cfg;
          for (int i = 0; i < 3; i++) p.mark("1", "optional", "1", "NO_AUDIT_TABLE");
          String sql =
              "select failure_count f,total_errors t from collector_state where"
                  + " collector_key='optional' and cluster_id=1";
          assertEquals(0, db.need(sql).n("f"));
          assertEquals(0, db.need(sql).n("t"));
          p.mark("1", "optional", "1", "DENIED");
          p.mark("1", "optional", "1", "TIMEOUT");
          assertEquals(2, db.need(sql).n("f"));
          p.mark("1", "optional", "1", null);
          assertEquals(0, db.need(sql).n("f"));
          assertEquals(2, db.need(sql).n("t"));
          assertEquals(
              1,
              db.count(
                  "select count(*) from collector_gap where collector_key='optional' and"
                      + " status_code='RECOVERED'"));
          System.out.println(
              "PASS optional source excluded, denied + timeout counted, consecutive cleared,"
                  + " retained recovered gap");
        });
  }
}

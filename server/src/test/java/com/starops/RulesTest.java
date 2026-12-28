package com.starops;

import static com.starops.J.*;
import static com.starops.StarRocks3322Adapter.*;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.*;
import java.time.ZoneId;
import java.util.*;
import org.junit.jupiter.api.Test;

class RulesTest {
  @Test
  void defaultPasswordExceptionIsLocalToAdmin() {
    Auth auth = new Auth(null, null);
    assertThrows(Fault.class, () -> auth.local("reader", Auth.DEFAULT_ADMIN_PASSWORD, true));
    assertThrows(Fault.class, () -> auth.local("reader", Auth.DEFAULT_ADMIN_PASSWORD, false));
    assertThrows(Fault.class, () -> auth.local("admin", "654321", false));
    assertThrows(Fault.class, () -> auth.encode(Auth.DEFAULT_ADMIN_PASSWORD));
  }

  @Test
  void initialPasswordIsSeparateFromPasswordChanges() {
    Auth auth = new Auth(null, null);
    for (String pass : List.of("1", "123456", "a".repeat(11))) {
      assertTrue(auth.encoder.matches(pass, auth.encodeInitial(pass)));
      assertThrows(Fault.class, () -> auth.encode(pass));
    }
    for (String pass : List.of("", "   ", "a".repeat(129))) {
      assertThrows(Fault.class, () -> auth.encodeInitial(pass));
      assertThrows(Fault.class, () -> auth.encode(pass));
    }
    for (String pass : List.of("a".repeat(12), "a".repeat(128))) {
      assertTrue(auth.encoder.matches(pass, auth.encodeInitial(pass)));
      assertTrue(auth.encoder.matches(pass, auth.encode(pass)));
    }
  }

  @Test
  void contracts() throws Exception {
    Contract c = new Contract();
    assertEquals(126, c.routes.size());
    assertFalse(c.routes.stream().anyMatch(r -> r.path().endsWith("/dingtalk/preview")));
    assertEquals(
        4,
        c.routes.stream()
            .filter(
                r -> r.path().contains("/metadata") && r.schema().s("x-permission").equals("ADMIN"))
            .count());
    assertEquals(
        "alert.view",
        Contract.spec
            .obj("paths")
            .obj("/clusters/{cid}/alerts/stream")
            .obj("get")
            .s("x-permission"));
    assertEquals(49, Auth.perms.strings("actions").size());
    for (var sample :
        JSON.readTree(Files.readString(Path.of("docs/starops-v13/tests/contract-cases.json")))) {
      J test = parse(sample.toString());
      J schema = j("$ref", test.s("model"));
      if (test.b("expected"))
        assertDoesNotThrow(
            () -> c.transform(null, schema, test.obj("value"), true), test.s("model"));
      else
        assertThrows(
            Fault.class, () -> c.transform(null, schema, test.obj("value"), true), test.s("model"));
    }
  }

  @Test
  void counters() {
    String s =
        "# TYPE starrocks_fe_query_total counter\n"
            + "starrocks_fe_query_total{user=\"a\"} 9999\n"
            + "starrocks_fe_query_total 450\n";
    assertEquals(450d, Metrics.read(s, "read_qps", "counter"));
    assertNull(Metrics.read(s + s, "read_qps", "counter"));
    assertNull(Metrics.read(s, "read_qps", "gauge"));
    assertEquals(30, Metrics.delta(100, 550, 15000, 15000, true).num("value"));
    assertEquals(60e6, Metrics.delta(1, 900000001, 15000, 15000, true).num("value"));
    assertEquals("GAP", Metrics.delta(0, 1, 37501, 15000, true).s("quality"));
    assertEquals("RESET", Metrics.delta(55, 3, 15000, 15000, true).s("quality"));
    assertEquals("RESET", Metrics.delta(0, 1, 15000, 15000, false).s("quality"));
    assertEquals(70.6, pct("70.6 %"));
    assertEquals(1536L, bytes("1.5 KB"));
  }

  @Test
  void streamFacts() {
    J r =
        j(
            "type",
            "STREAM_LOAD",
            "state",
            "FINISHED",
            "txn_id",
            "22",
            "db_name",
            "dw",
            "end_time_ms",
            "2026-10-12 10:12:30",
            "num_load_bytes",
            "1200");
    var zone = ZoneId.of("Asia/Shanghai");
    assertEquals("2026-10-12T10:12:30+08:00", stream(r, zone, true).s("at"));
    assertEquals(1200, stream(r, zone, true).n("amount"));
    assertFalse(stream(r, zone, false).containsKey("amount"));
    assertFalse(stream(r.with("num_load_bytes", "-1"), zone, true).containsKey("amount"));
    for (String s : List.of("COMMITED", "PREPARED", "PUBLISH_TIMEOUT", "CANCELLED"))
      assertNull(stream(r.with("state", s), zone, true));
  }

  @Test
  void scope() {
    J grant = j("scopeMode", "DB", "values", List.of("dw"));
    assertFalse(Queries.allowed(grant, j("database", "dw")));
    assertTrue(Queries.allowed(grant, j("flags", j("referencedDbs", List.of("dw")))));
    assertFalse(Queries.allowed(grant, j("flags", j("referencedDbs", List.of("dw", "private")))));
    assertEquals(
        "select * from dw.orders where id=? and name=?",
        Queries.mask("select * from dw.orders where id=9333 and name='Alice'"));
    assertFalse(safe("token=foobar").contains("foobar"));
    assertTrue(Api.csv(List.of(j("field", "=100+2"))).contains("'=100"));
  }

  @Test
  void timing() {
    assertEquals(0, cursor(1));
    assertEquals(1797999995000000001L, cursor(1798000000000000001L));
    for (int ms : List.of(4999, 5000, 5001)) {
      assertEquals(ms >= 5000, Queries.slow(j("state", "SUCCESS", "durationMs", ms), j()));
      assertFalse(Queries.slow(j("state", "FAILED", "durationMs", ms), j()));
    }
    assertEquals(9000, Queries.p95(List.of(j("durationMs", 1), j("durationMs", 9000))));
  }

  @Test
  void graph() {
    assertEquals("MISSING", Queries.parsePlan("").s("kind"));
    var plan =
        Queries.parsePlan(
            "Fragment 0\n"
                + "ROOT(id=1)\n"
                + " └─EXCHANGE(id=2)\n"
                + "Fragment 1\n"
                + "SCAN(id=4)\n"
                + "SQL: select 'secret'");
    assertEquals(3, plan.list("nodes").size());
    assertEquals(1, plan.list("edges").size());
    assertFalse(plan.s("maskedText").contains("secret"));
  }

  @Test
  void safety() {
    List<J> nodes = new ArrayList<>();
    for (String role : List.of("LEADER", "FOLLOWER", "FOLLOWER", "OBSERVER"))
      nodes.add(j("id", "" + nodes.size(), "role", role, "alive", true));
    assertTrue(Operations.quorum(nodes, Set.of("0")));
    assertFalse(Operations.quorum(nodes, Set.of("1", "2")));
    assertFalse(Operations.quorum(nodes.subList(0, 1), Set.of("0")));
    assertFalse(Operations.tablet(3, "MAJORITY", 2, List.of("a", "a")));
    assertFalse(Operations.tablet(3, "ALL", 2, List.of("a", "b")));
    assertTrue(Operations.tablet(3, "MAJORITY", 2, List.of("a", "b")));
    assertFalse(Operations.tablet(3, "ONE", 2, null));
  }

  @Test
  void serviceTemplates() {
    J policy = ServiceControl.policy, e = j();
    for (String k : policy.strings("requiredEvidence")) e.with(k, true);
    assertEquals(
        "BE_TERM_AFTER_DRAIN",
        ServiceControl.stopMechanism("BE", List.of("be/bin/stop_be.sh", "-g"), e, true));
    assertEquals(
        "BLOCK", ServiceControl.stopMechanism("BE", List.of("be/bin/stop_be.sh"), e, true));
    assertEquals(
        "BLOCK",
        ServiceControl.stopMechanism("FE", List.of("fe/bin/stop_fe.sh", "--timeout"), e, true));
    assertEquals(
        "BLOCK", ServiceControl.stopMechanism("FE", List.of("fe/bin/stop_fe.sh"), e, false));
    assertEquals(
        "BLOCK",
        ServiceControl.stopMechanism(
            "FE", List.of("fe/bin/stop_fe.sh"), e.with("identityMatches", false), true));
    assertEquals("PAUSED", ServiceControl.timeout(false));
    assertEquals("NEEDS_REVIEW", ServiceControl.timeout(true));
    J req =
        j(
            "node",
            j("engineId", "fe-1"),
            "epoch",
            5,
            "dispatchKey",
            "test",
            "issuedMs",
            now(),
            "phase",
            "DRAIN");
    J resp =
        j(
            "epoch",
            5,
            "dispatchKey",
            "test",
            "engineId",
            "fe-1",
            "identityMatches",
            true,
            "fenced",
            true,
            "mounts",
            true,
            "observedMs",
            now(),
            "trafficBlocked",
            true,
            "drainConfirmed",
            true,
            "allSourcesCovered",
            true);
    assertTrue(ServiceControl.verify(req, resp));
    assertFalse(ServiceControl.verify(req, resp.with("epoch", 4)));
    assertFalse(ServiceControl.verify(req, resp.with("epoch", 5, "drainConfirmed", false)));
  }

  @Test
  void hostWeights() {
    J a = j("boot", "x", "cores", 4, "total", 100, "available", 50, "idle", 100, "ticks", 200),
        b = a.copy().with("cores", 1, "total", 300, "available", 250);
    J before = j("at", 10, "hosts", j("a", a, "b", b));
    J after =
        j(
            "at",
            15010,
            "hosts",
            j("a", a.copy().with("ticks", 300, "idle", 150), "b", b.copy().with("ticks", 300)));
    J r = HostMetrics.summarize(before, after, 15000);
    assertEquals(60, r.num("cpu_pct"));
    assertEquals(25, r.num("mem_pct"));
    assertFalse(HostMetrics.summarize(before, after, 1000).containsKey("cpu_pct"));
    assertEquals(
        8, Metrics.weighted(List.of(j("val", 2, "duration", 1), j("val", 10, "duration", 3))));
  }

  @Test
  void asyncCompletion() {
    assertEquals("WAIT", WorkloadControl.status(List.of(j("state", "COMMITED"))));
    assertEquals("UNKNOWN", WorkloadControl.status(List.of()));
    assertEquals("VERIFIED", WorkloadControl.status(List.of(j("state", "SUCCESS"))));
    assertEquals("UNKNOWN", WorkloadControl.status(List.of(j("state", "ACCEPTED"))));
  }
}

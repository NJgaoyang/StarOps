package com.starops;

import static com.starops.J.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class WorkspaceTest {
  @Test
  void sortIsStableAndMissingLast() {
    var input =
        List.of(
            j("id", 1),
            j("id", 4, "elapsedMs", 100, "durationMs", 12),
            j("id", 2, "elapsedMs", 100, "durationMs", 200),
            j("id", 3, "elapsedMs", 999, "durationMs", 1));
    for (boolean live : List.of(false, true))
      for (String order : List.of("ASC", "DESC")) {
        var keys =
            input.stream()
                .sorted(Queries.queryOrder("DURATION_" + order, live))
                .map(r -> r.s("id"))
                .toList();
        assertEquals(
            live
                ? order.equals("ASC") ? List.of("2", "4", "3", "1") : List.of("3", "2", "4", "1")
                : order.equals("ASC") ? List.of("3", "4", "2", "1") : List.of("2", "4", "3", "1"),
            keys);
      }
    assertEquals(2004L, Queries.counter("2.004 s", 1000));
    assertEquals(20L, Queries.counter("20 rows", 1));
    assertNull(Queries.counter("unknown", 1));
  }

  @Test
  void statementScope() {
    assertEquals(
        "SELECT SUM(amount) FROM activity",
        Studio.statement(" SELECT SUM(amount) FROM activity; "));
    for (String q :
        List.of(
            "DROP TABLE t",
            "select 1; select 2",
            "select sleep(5)",
            "select @a",
            "CREATE TABLE t (id int)",
            "DELETE FROM activity",
            "update activity set x=1",
            "insert into t values (1)",
            "select * from t; delete from t",
            "select * from files('x')",
            "select 1 into outfile 'x'",
            "select external_query(1)",
            "select /* test */ 1",
            "select 1 into dumpfile x",
            "select 1;create table t(id int)",
            "select /*hint*/ 1")) assertThrows(Fault.class, () -> Studio.statement(q));
  }

  @Test
  void clusterSelect() {
    for (String sql :
        List.of(
            "select a.event_time from starops_workspace.activity as a",
            "select * from sys.fe_locks",
            "select count(1) from activity",
            "select * from other.t limit 1",
            "select 'delete;create' as note",
            "select * from information_schema.tables",
            "select 1 union all select 2")) assertEquals(sql, Studio.statement(sql));
  }

  @Test
  void sharedAccountRequiresExplicitAccess() {
    var req = mock(jakarta.servlet.http.HttpServletRequest.class);
    when(req.getRequestURI()).thenReturn("/api/v1/clusters/1/desk/run");
    when(req.getMethod()).thenReturn("POST");
    Request x = new Request(req, null);
    x.user = j("role", "USER");
    x.grant = j("scopeMode", "ALL", "actions", List.of("sql.view", "sql.catalog", "sql.editor"));
    assertFalse(Studio.canQuery(x));
    x.grant.with("actions", List.of("sql.view", "sql.catalog", "sql.editor", "sql.clusterQuery"));
    assertTrue(Studio.canQuery(x));
    x.grant.with("scopeMode", "DB");
    assertFalse(Studio.canQuery(x));
    x.user = j("role", "ADMIN");
    assertTrue(Studio.canQuery(x));
    for (String sql : List.of("CREATE TABLE t(i int)", "DELETE FROM t", "select 1;drop table t")) {
      x.b = j("sql", sql, "limit", 10);
      var sr = mock(StarRocks3322Adapter.class);
      var studio = new Studio(null, null, sr);
      assertThrows(Fault.class, () -> studio.run(x, "test", new Properties()));
      verifyNoInteractions(sr);
    }
  }

  @Test
  void logClock() {
    assertEquals(
        "2026-11-01T10:03:04+08:00",
        Desk.logTime(j("message", "2026-11-01 10:03:04.012 WARN"), ZoneId.of("Asia/Shanghai")));
    assertTrue(
        Desk.logTime(j("message", "E0420 10:03:04.012 ERROR"), ZoneId.of("UTC"))
            .endsWith("04-20T18:03:04+08:00"));
    assertEquals("", Desk.logTime(j("message", "trace"), ZoneId.of("UTC")));
  }

  @Test
  void sameConnectionOnTwoFeAndMissingSource() throws Exception {
    Properties p = new Properties();
    Desk d =
        new Desk() {
          @Override
          Properties monitorAccount(String c) {
            return p;
          }

          @Override
          List<String> seeds(String c) {
            return List.of("a", "b");
          }
        };
    d.cfg = mock(Settings.class);
    d.monitor = mock(Monitor.class);
    d.poll = mock(PollScheduler.class);
    d.sr = mock(StarRocks3322Adapter.class);
    Request x = mock(Request.class);
    x.c = "1";
    x.grant = j("scopeMode", "ACCOUNT", "values", List.of("alice"));
    p.setProperty("jdbc.a", "a");
    p.setProperty("jdbc.b", "b");
    when(d.poll.frontends("1"))
        .thenReturn(
            List.of(
                j("id", "a", "host", "a", "generation", "g"),
                j("id", "b", "host", "b", "generation", "g")));
    for (String host : List.of("a", "b")) {
      var conn = mock(java.sql.Connection.class);
      when(d.sr.connectFe(argThat(fe -> fe != null && fe.s("seed").equals(host)), eq(p), eq(false)))
          .thenReturn(conn);
      when(d.sr.sessionQuery(conn, "select connection_id() as cid"))
          .thenReturn(List.of(j("cid", 9)));
      when(d.sr.sessionQuery(conn, "show variables like 'forward_to_leader'"))
          .thenReturn(List.of(j("value", "false")));
      when(d.sr.sessionQuery(conn, "show processlist"))
          .thenReturn(
              List.of(
                  j("id", 7, "user", "alice", "host", "private", "info", "secret"),
                  j("id", 8, "user", "bob"),
                  j("id", 9, "user", "alice")));
    }
    J all = d.sessions(x);
    assertEquals(
        List.of("a/g/7", "b/g/7"), all.list("items").stream().map(a -> a.s("id")).toList());
    assertFalse(all.b("partial"));
    assertFalse(json(all).contains("secret"));
    assertFalse(json(all).contains("private"));
    doThrow(new java.sql.SQLException())
        .when(d.sr)
        .connectFe(argThat(fe -> fe != null && fe.s("seed").equals("b")), eq(p), eq(false));
    J partial = d.sessions(x);
    assertTrue(partial.b("partial"));
    assertEquals(1, partial.list("items").size());
    when(d.poll.frontends("1"))
        .thenReturn(List.of(j("id", "x", "host", "x"), j("id", "y", "host", "y")));
    J proxy = d.sessions(x);
    assertTrue(proxy.b("ready"));
    assertTrue(proxy.b("partial"));
    assertEquals("入口快照", proxy.s("scope"));
    assertEquals(List.of("7"), proxy.list("items").stream().map(r -> r.s("connectionId")).toList());
    assertEquals("代理入口", proxy.list("items").getFirst().s("fe"));
    assertFalse(json(proxy).contains("private"));
    doThrow(new java.sql.SQLException())
        .when(d.sr)
        .connectFe(argThat(fe -> fe != null && fe.s("seed").equals("a")), eq(p), eq(false));
    J unavailable = d.sessions(x);
    assertFalse(unavailable.b("ready"));
    assertTrue(unavailable.list("items").isEmpty());
    assertEquals("未能读取会话", unavailable.s("message"));
  }

  @Test
  void proxyOnlyUsesVerifiedFeAddresses() {
    var seeds = List.of("gateway:19031");
    var account = new WebMonitor.Account(seeds, j("clusterId", "42"), "Asia/Shanghai");
    List<J> fes = new ArrayList<>(), rows = new ArrayList<>();
    for (int n = 1; n <= 3; n++) {
      fes.add(j("id", "" + n, "host", "fe" + n, "port", 9030 + n, "engineId", "42:node" + n));
      rows.add(j("ip", "fe" + n, "queryport", 9030 + n, "name", "node" + n, "clusterid", "42"));
    }
    var targets = PollScheduler.sessionTargets(fes, seeds, account, rows);
    assertEquals(
        List.of("fe1:9031", "fe2:9032", "fe3:9033"),
        targets.stream().map(t -> t.s("seed")).toList());
    assertTrue(targets.stream().allMatch(t -> t.b("discovered")));
    rows.get(0).with("clusterid", "52");
    rows.get(1).with("queryport", 9999);
    assertEquals(
        List.of("fe3:9033"),
        PollScheduler.sessionTargets(fes, seeds, account, rows).stream()
            .map(t -> t.s("seed"))
            .toList());
    assertTrue(PollScheduler.sessionTargets(fes, seeds, account, List.of()).isEmpty());
    fes.getFirst().with("recent", true);
    assertEquals(
        "fe1:9031",
        PollScheduler.sessionTargets(fes, seeds, account, List.of()).getFirst().s("seed"));
    assertTrue(
        PollScheduler.sessionTargets(fes, seeds, account, rows).stream()
            .noneMatch(t -> t.s("seed").equals("fe1:9031")));
    fes.getFirst().with("engineId", "51:node1");
    assertTrue(PollScheduler.sessionTargets(fes, seeds, account, List.of()).isEmpty());
  }

  @Test
  void sessionActionRequiresTheOriginalConnectionAndQuery() throws Exception {
    var fe = j("id", "1", "seed", "fe:9030", "generation", "g");
    var row =
        j(
            "id",
            "12",
            "host",
            "client:5678",
            "user",
            "alice",
            "connectionstarttime",
            "2026-12-28 14:20:00",
            "command",
            "Query");
    String key = Desk.sessionKey("3", fe, row, "q1");
    assertFalse(key.isEmpty());
    assertNotEquals(key, Desk.sessionKey("3", fe, row, "q2"));
    assertNotEquals(key, Desk.sessionKey("3", fe.copy().with("generation", "new"), row, "q1"));
    assertNotEquals(key, Desk.sessionKey("3", fe, row.copy().with("host", "client:5679"), "q1"));
    assertEquals(
        "",
        Desk.sessionKey(
            "3", fe, row.copy().with("info", SqlSource.MARKER + "SHOW FRONTENDS"), "q1"));
    var x = mock(Request.class);
    x.b = j("sessionKey", key);
    x.detail = j();
    x.op = "postDeskStopQuery";
    var conn = mock(java.sql.Connection.class);
    assertThrows(
        Fault.class,
        () -> Desk.applySession(x, conn, row, "q2", Desk.sessionKey("3", fe, row, "q2")));
    assertThrows(Fault.class, () -> Desk.applySession(x, conn, row, "", key));
    verifyNoInteractions(conn);
    var st = mock(java.sql.Statement.class);
    when(conn.createStatement()).thenReturn(st);
    Desk.applySession(x, conn, row, "q1", key);
    verify(st).execute("KILL QUERY 12");
    x.op = "postDeskDisconnect";
    Desk.applySession(x, conn, row, "q1", key);
    verify(st).execute("KILL CONNECTION 12");
  }
}

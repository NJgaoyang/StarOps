package com.starops;

import static com.starops.J.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CollectionUpgradeTest {
  static String gauge = "# TYPE starrocks_fe_connection_total gauge\n";
  static String user = "starrocks_fe_connection_total{user=\"a\"} 3\n";

  @Test
  void usersAndTotal() {
    var total = Metrics.connections(gauge + user + "starrocks_fe_connection_total 4\n");
    assertEquals(4., total.value());
    assertEquals("GLOBAL", total.source());
    var parts = Metrics.connections(gauge + user + "starrocks_fe_connection_total{user=\"b\"} 2");
    assertEquals(5., parts.value());
    assertEquals("USERS", parts.source());
    assertEquals(0., Metrics.connections(gauge + user.replace(" 3", " 0")).value());
  }

  @Test
  void malformedBreakdowns() {
    for (String rest :
        List.of(
            user,
            "starrocks_fe_connection_total{type=\"x\"} 2",
            user.replace(" 3", " NaN"),
            user.replace(" 3", " -3"),
            user.replace(" 3", " 0.5"),
            "starrocks_fe_connection_total ."))
      assertNull(Metrics.connections(gauge + user + rest).value(), rest);
    assertNull(Metrics.connections(gauge).value());
  }

  J fe = j("id", 1, "host", "fe", "kind", "FE", "queryPort", 9030, "httpPort", 8030);
  J be = j("id", 2, "host", "be", "kind", "BE", "httpPort", 8040);

  J container(String host, String net, int port, int published) {
    return j(
        "host",
        host,
        "networks",
        j(net, "172.20.0.2"),
        "ports",
        j(port + "/tcp", List.of(j("HostIp", "0.0.0.0", "HostPort", published))));
  }

  @Test
  void docker() {
    var nodes = List.of(fe, be);
    J a = container("fe", "prod", 9030, 19030), b = container("be", "prod", 8040, 18040);
    String seed = "10.12.12.1:19030";
    var m = NodeRoutes.mapped(nodes, seed, List.of(a, b));
    assertEquals("10.12.12.1:18040", m.get("be.be"));
    assertEquals("172.20.0.2:8030", m.get("fe.fe"));
    assertFalse(NodeRoutes.mapped(nodes, seed, List.of(a, b, b)).containsKey("be.be"));
    assertFalse(
        NodeRoutes.mapped(nodes, seed, List.of(a, container("be", "other", 8040, 18040)))
            .containsKey("be.be"));
    assertTrue(NodeRoutes.mapped(nodes, "10.12.12.1:9030", List.of(a, b)).isEmpty());
    assertFalse(NodeRoutes.validBody("starrocks_be_total 1", "FE"));
    assertTrue(NodeRoutes.validBody("starrocks_be_total 1", "BE"));
    assertEquals("", NodeRoutes.localIp("192.0.2.88"));
  }

  @Test
  void latency() {
    assertEquals("1", Metrics.singleFe(List.of(fe)));
    var all = List.of(fe, j("kind", "FE", "id", 3, "status", "OFFLINE"));
    assertEquals("", Metrics.singleFe(all));
    J metric = j("key", "metrics", "status", "OK", "target", "1", "lastSuccessAt", "now");
    J dist =
        j("key", "latency_distribution", "status", "UNSUPPORTED", "reasonCode", "NO_DISTRIBUTION");
    J rates = j("1", j("p95", true));
    CollectionStatus.present(List.of(metric, dist), j(), rates, j(), List.of(fe, be));
    assertEquals("OK", dist.s("displayStatus"));
    assertEquals("now", dist.s("lastSuccessAt"));
    CollectionStatus.present(List.of(metric, dist), j(), rates, j(), all);
    assertEquals("PARTIAL", dist.s("displayStatus"));
  }

  @Test
  void coverage() {
    var rows =
        CollectionStatus.present(
            List.of(
                j("key", "loads", "target", "cluster", "status", "OK"),
                j("key", "attempts", "status", "UNSUPPORTED", "reasonCode", "NO_ATTEMPT_TABLE"),
                j("key", "audit", "status", "UNSUPPORTED"),
                j("key", "metrics", "status", "GAP"),
                j("target", 8, "status", "STALE")),
            j(),
            j(),
            j(),
            List.of(fe));
    assertEquals(
        List.of("OK", "PARTIAL", "NOT_CONFIGURED", "COLLECT_FAILED"),
        rows.stream().map(r -> r.s("displayStatus")).toList());
  }

  @Test
  void logIdentity(@TempDir Path temp) throws Exception {
    var cfg = mock(Settings.class);
    when(cfg.secretDir()).thenReturn(temp.resolve("secrets").toString());
    AuditReader reader = new AuditReader(mock(Db.class), null, cfg);
    Path dir = Files.createDirectories(reader.directory("by-fe", "1:node_2"));
    Path file = Files.createFile(dir.resolve("fe.audit.log"));
    var seeds = List.of("10.10.2.3:9030");
    assertNull(reader.find("", fe.with("engineId", "2:node_2"), seeds));
    assertNotNull(reader.find("", fe.with("engineId", "1:node_2"), seeds));
    Files.delete(file);
    Files.createSymbolicLink(file, Files.createFile(temp.resolve("unrelated")));
    assertNull(reader.find("", fe, seeds));
  }
}

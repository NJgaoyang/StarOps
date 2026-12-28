package com.starops;

import static com.starops.J.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import org.junit.jupiter.api.Test;

class DiscoveryTest {
  @Test
  void auditColumns() {
    var f = new HashMap<String, String>();
    for (String name :
        "query_id timestamp QueryTime user db state scan_bytes scan_rows return_rows stmt"
            .split(" ")) f.put(name.toLowerCase(Locale.ROOT), name);
    assertEquals("auditTable", Discovery.identify(f));
    var projection = Discovery.auditSelect(f, false);
    assertTrue(projection.contains("`QueryTime` AS `Time`"));
    assertTrue(projection.contains("NULL AS `Digest`"));
    assertTrue(Discovery.auditSelect(f, true).isEmpty());
    f.remove("stmt");
    assertEquals("", Discovery.identify(f));
  }

  @Test
  void otherSources() {
    assertEquals(
        "attemptTable",
        Discovery.identify(Map.of("attempt_id", "attempt_id", "sent_at", "sent_at")));
    assertEquals(
        "latencyTable",
        Discovery.identify(
            Map.of(
                "start_ms",
                "start_ms",
                "bins",
                "bins",
                "engine_id",
                "engine_id",
                "complete",
                "complete",
                "sample_count",
                "sample_count")));
    assertThrows(Fault.class, () -> Discovery.qualified("db.logs;drop"));
    assertThrows(Fault.class, () -> Discovery.qualified("x.y.z"));
    var result =
        Discovery.summary(j("replicaProbeTable", "a.b", "checked", 5, "abnormal", 2)).getLast();
    assertEquals("WARNING", result.s("status"));
    assertTrue(result.s("note").contains("异常 2"));
  }

  @Test
  void pinIdentity() {
    J input =
        j(
            "mode",
            "PASSWORD",
            "host",
            "fe1",
            "address",
            "db.test:2222",
            "user",
            "reader",
            "fingerprint",
            "SHA256:" + "a".repeat(43));
    var old = List.of(input.copy().with("secret", "example"));
    assertEquals("example", Sources.credential(input, old).s("secret"));
    for (var entry :
        Map.of(
                "mode",
                "KEY",
                "host",
                "fe2",
                "user",
                "root",
                "address",
                "db.test:22",
                "fingerprint",
                "SHA256:" + "b".repeat(43))
            .entrySet())
      assertThrows(
          Fault.class,
          () -> Sources.credential(input.copy().with(entry.getKey(), entry.getValue()), old));
  }

  @Test
  void neverForwardCredentials() {
    Properties p = new Properties();
    p.setProperty("fe.node", "node:8030");
    Sources.apply(
        p, j("nodes", List.of(j("kind", "FE", "host", "node", "address", "target:8888"))));
    assertEquals("true", p.getProperty("anonymous.fe.node"));
    assertEquals("target:8888", p.getProperty("fe.node"));
  }

  @Test
  void linuxSample() {
    var result =
        HostMetrics.linux(
            List.of("cpu  10 20 30 40 50 60 70 80 90", "cpu0 1", "cpu1 2"),
            List.of("MemTotal: 200 kB", "MemAvailable: 120 kB"),
            "boot");
    assertEquals(2, result.n("cores"));
    assertEquals(360, result.n("ticks"));
    assertEquals(122880, result.n("available"));
  }
}

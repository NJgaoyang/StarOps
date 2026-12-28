package com.starops;

import static com.starops.J.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import org.junit.jupiter.api.Test;

class LatencyTest {
  static final long T = 1798182000000L;

  static J row(long t, int expected, int covered, int sample) {
    return j(
        "stamp",
        iso(t),
        "bins",
        j("" + sample, 100),
        "samples",
        100,
        "expected",
        expected,
        "covered",
        covered,
        "verified",
        expected == covered);
  }

  @Test
  void nearestRank() {
    var bins = new TreeMap<Long, Long>(Map.of(0L, 50L, 4L, 40L, 12L, 5L, 80L, 4L, 300L, 1L));
    assertEquals(
        List.of(0L, 4L, 12L, 80L),
        Latency.LEVELS.stream().map(p -> Latency.rank(bins, p)).toList());
    assertThrows(Fault.class, () -> Latency.rank(new TreeMap<>(), 95));
  }

  @Test
  void sourcesDoNotDoubleCount() {
    J exact = row(T, 3, 3, 400), audit = row(T, 3, 3, 10);
    J a = Latency.combine(List.of(exact), List.of(audit), T, 15000).getFirst();
    assertEquals("完整分布", a.s("basis"));
    assertEquals(400, a.n("latency_p95_ms"));
    assertEquals(
        "全 FE 审计",
        Latency.combine(List.of(exact), List.of(audit, row(T + 15000, 3, 3, 20)), T, 30000)
            .getFirst()
            .s("basis"));
    assertTrue(
        Latency.combine(List.of(exact.with("bins", j(), "samples", 0)), List.of(audit), T, 15000)
            .isEmpty());
  }

  @Test
  void incompleteAndMissing() {
    assertTrue(Latency.combine(List.of(), List.of(), T, 15000).isEmpty());
    var rows =
        Latency.combine(List.of(), List.of(row(T, 3, 2, 7), row(T + 30000, 3, 3, 13)), T, 15000);
    assertEquals(2, rows.size());
    assertTrue(rows.getFirst().b("bad"));
    assertEquals(2, rows.getLast().n("idx"));
    assertFalse(rows.getLast().b("bad"));
    assertTrue(Latency.combine(List.of(), List.of(row(T, 3, 3, 7)), T, 30000).getFirst().b("bad"));
  }

  @Test
  void unknownIdentityAndMissingDuration() {
    var a = new Latency.Audit();
    var ids = Set.of("1", "2", "3");
    for (String id : ids) a.add(j("fe", id, "ms", 10, "n", 2), ids);
    assertTrue(a.verified(ids));
    assertEquals(6, a.samples);
    a.add(j("ms", 0, "n", 3), ids);
    assertFalse(a.verified(ids));
    a.add(j("fe", "1", "n", 2), ids);
    assertEquals(9, a.samples);
  }

  @Test
  void noInventedClusterValue() {
    var rows =
        Latency.maxima(
            List.of(
                List.of(j("idx", 0, "val", 100)),
                List.of(j("idx", 0, "val", 80)),
                List.of(j("idx", 1, "val", 90))));
    assertEquals(100, rows.getFirst().num("val"));
    assertEquals(90, rows.getLast().num("val"));
    assertTrue(rows.stream().allMatch(r -> r.b("bad") && r.s("basis").equals("FE 最大值")));
    assertTrue(Latency.maxima(List.of(List.of())).isEmpty());
  }

  @Test
  void nativeFormat() {
    var engine =
        new EngineMetrics(
            "starrocks_fe_query_latency_ms{quantile=\"0.5\"} 7\n"
                + "starrocks_fe_query_latency_ms{quantile=\"0.90\"} 25");
    assertEquals(7., engine.value(EngineMetrics.specs.get("fe_p50_ms")));
    assertEquals(25., engine.value(EngineMetrics.specs.get("fe_p90_ms")));
  }

  @Test
  void optionalAuditIdentity() {
    Map<String, String> fields = new HashMap<>();
    for (String key :
        "QueryId Timestamp Time User Db State ScanBytes ScanRows ReturnRows Stmt FeIp IsQuery"
            .split(" ")) fields.put(key.toLowerCase(Locale.ROOT), key);
    String select = Discovery.auditSelect(fields, false);
    assertTrue(select.contains("`FeIp` AS StarOpsFE"));
    assertTrue(select.contains("`IsQuery` AS StarOpsQuery"));
  }
}

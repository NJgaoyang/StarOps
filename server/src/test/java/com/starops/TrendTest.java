package com.starops;

import static com.starops.J.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import org.junit.jupiter.api.Test;

class TrendTest {
  @Test
  void auditCountAndRankAcrossIntervals() {
    long t = LatencyTest.T;
    var rows =
        Latency.combine(
            List.of(),
            List.of(LatencyTest.row(t, 3, 3, 5), LatencyTest.row(t + 30000, 3, 3, 9)),
            t,
            60000);
    for (int level : Latency.LEVELS) {
      J r = Latency.project(rows, Latency.key(level)).getFirst();
      assertEquals(200, r.n("samples"));
      assertEquals(level == 50 ? 5 : 9, r.n("val"));
      assertTrue(r.s("detail").contains("3/3"));
    }
  }

  @Test
  void gapsHaveNoInventedValues() {
    var ps =
        Metrics.points(
            List.of(
                j("idx", 0, "val", 0, "duration", 15000), j("idx", 3, "val", 9, "duration", 15000)),
            0,
            60000,
            15000,
            15000,
            false);
    var gap = j("collector", "audit", "target", "1", "beg", 30000, "end", 45000);
    assertTrue(
        Metrics.annotate(
            ps, List.of(gap), "latency_p95_ms", "cluster", "全 FE 审计", 0, 60000, 15000));
    assertEquals(0, ps.getFirst().num("value"));
    assertEquals("暂无业务查询样本", ps.get(1).s("reason"));
    assertFalse(ps.get(1).containsKey("value"));
    assertTrue(ps.get(2).b("recoveredGap"));
    assertFalse(ps.get(2).b("interrupted"));
    assertFalse(ps.get(2).containsKey("value"));
    assertFalse(ps.getLast().b("interrupted"));
  }

  @Test
  void onlyRelevantCollectorAndHostAreMarked() {
    var ps =
        Metrics.points(
            List.of(j("idx", 0, "val", 2, "duration", 15000), j("idx", 1, "resetFlag", 1)),
            0,
            30000,
            15000,
            15000,
            false);
    var gaps = List.of(j("collector", "metrics", "kind", "FE", "target", "7", "beg", 5000));
    for (String key :
        List.of("cpu_pct", "read_Bps", "mem_pct", "topology_down", "successful_batches"))
      assertFalse(Metrics.annotate(ps, gaps, key, "cluster", "", 0, 30000, 15000));
    assertFalse(Metrics.annotate(ps, gaps, "fe_p95_ms", "8", "", 0, 30000, 15000));
    assertEquals("RESET", ps.getLast().s("quality"));
    assertTrue(Metrics.annotate(ps, gaps, "fe_p95_ms", "7", "", 0, 30000, 15000));
    assertEquals("PARTIAL", ps.getFirst().s("quality"));
    assertEquals(2, ps.getFirst().n("value"));
    assertTrue(ps.getLast().b("interrupted"));
  }

  @Test
  void clockDriftAndBaselineAreDistinct() {
    var ps =
        Metrics.points(
            List.of(
                j("idx", 0, "val", 0, "duration", 15000, "lastMs", 14950),
                j("idx", 2, "val", 3, "duration", 15100, "firstMs", 30050, "lastMs", 30050),
                j("idx", 5, "firstMs", 80000, "duration", 0)),
            0,
            83000,
            15000,
            15000,
            true);
    assertTrue(ps.get(1).s("reason").contains("15.1 秒"));
    assertTrue(ps.get(1).s("reason").contains("时段边界"));
    assertTrue(ps.get(3).s("reason").contains("超过 37.5 秒上限"));
    assertEquals(ps.get(3).get("reason"), ps.get(4).get("reason"));
    assertTrue(ps.get(5).s("reason").contains("基线"));
    assertEquals(iso(83000), ps.getLast().s("until"));
    assertFalse(ps.getFirst().containsKey("until"));
    assertEquals(0, ps.getFirst().num("value"));
    assertFalse(ps.get(3).containsKey("value"));
  }

  @Test
  void failureAttributionAndEvents() {
    var ps = List.of(j("quality", "GAP"), j("value", 1, "quality", "OK"));
    Metrics.annotate(ps, List.of(), "write_qps", "cluster", "", 0, 30000, 15000);
    assertEquals("无写入尝试记录", ps.getFirst().get("reason"));
    var gaps =
        List.of(
            j(
                "collector",
                "metrics",
                "target",
                "3",
                "kind",
                "BE",
                "beg",
                1000,
                "end",
                17000,
                "code",
                "HttpTimeoutException"));
    assertTrue(
        Metrics.annotate(ps, gaps, "stream_load_handled_qps", "cluster", "", 0, 30000, 15000));
    assertEquals("采集请求超时", ps.getFirst().get("reason"));
    assertTrue(ps.getLast().b("recoveredGap"));
    assertEquals("PARTIAL", ps.getLast().get("quality"));
    assertEquals(1, ps.getLast().n("value"));
    assertFalse(Metrics.failureReason("unknown_endpoint").contains("unknown_endpoint"));
  }

  @Test
  void schedulingDoesNotAccumulateDelayOrReplayDowntime() {
    assertEquals(30000, PollScheduler.nextPoll(15000, 15500, 15000));
    assertEquals(45000, PollScheduler.nextPoll(30000, 30700, 15000));
    assertEquals(105000, PollScheduler.nextPoll(45000, 90000, 15000));
  }

  @Test
  void recoveredGapsFollowActualBucketCoverage() {
    var closed =
        j(
            "collector",
            "audit",
            "target",
            "2240",
            "beg",
            0,
            "end",
            75000,
            "code",
            "AUDIT_LINE_LONG");
    var ps =
        Metrics.points(
            List.of(
                j("idx", 0, "val", 0, "duration", 15000),
                j("idx", 1, "val", 1, "duration", 14000),
                j("idx", 2, "val", 4, "duration", 15000, "bad", true),
                j("idx", 3, "resetFlag", 1)),
            0,
            90000,
            15000,
            15000,
            false);
    assertTrue(Metrics.annotate(ps, List.of(closed), "read_qps", "cluster", "", 0, 90000, 15000));
    assertFalse(ps.getFirst().b("recoveredGap"));
    assertFalse(ps.getFirst().containsKey("reason"));
    assertEquals("OK", ps.getFirst().s("quality"));
    for (int i = 1; i <= 4; i++) assertTrue(ps.get(i).b("recoveredGap"));
    assertFalse(ps.getLast().b("recoveredGap"));
    var full =
        Metrics.points(
            List.of(j("idx", 0, "val", 0, "duration", 15000)), 0, 15000, 15000, 15000, false);
    assertFalse(
        Metrics.annotate(full, List.of(closed), "read_qps", "cluster", "", 0, 15000, 15000));
  }

  @Test
  void activeWinsEvenWhenNoSamplesAndForEitherOrder() {
    J active = j("collector", "audit", "target", "2240", "beg", 15000, "code", "TIMEOUT");
    J closed = j("collector", "audit", "target", "2241", "beg", 0, "end", 30000);
    for (var gaps : List.of(List.of(active, closed), List.of(closed, active))) {
      var ps = Metrics.points(List.of(), 0, 30000, 15000, 15000, false);
      assertTrue(Metrics.annotate(ps, gaps, "read_qps", "cluster", "", 0, 30000, 15000));
      assertTrue(ps.getFirst().b("recoveredGap"));
      assertTrue(ps.getLast().b("interrupted"));
      assertFalse(ps.getLast().b("recoveredGap"));
      assertEquals("采集请求超时", ps.getLast().s("reason"));
    }
  }

  @Test
  void coarserAuditBucketsRequireEveryFeAndPeriod() {
    assertEquals(0.25, Metrics.auditCoverage(2, 2, 60000, 15000));
    assertEquals(1.0, Metrics.auditCoverage(8, 2, 60000, 15000));
    assertEquals(1.0, Metrics.auditCoverage(1, 1, 3000, 15000));
    var ps =
        Metrics.points(
            List.of(j("idx", 0, "val", 0, "duration", 60000, "auditCoverage", 0.75)),
            0,
            60000,
            60000,
            15000,
            false);
    assertEquals("PARTIAL", ps.getFirst().s("quality"));
    assertEquals(0, ps.getFirst().n("value"));
    assertEquals(.75, ps.getFirst().num("coverage"));
  }
}

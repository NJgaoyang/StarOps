package com.starops;

import static com.starops.J.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;

class ImmediateAlertsTest {
  static class MemoryDb extends Db {
    Map<String, J> docs = new HashMap<>();
    J active;

    @Override
    int run(String sql, Object... args) {
      return 1;
    }

    MemoryDb() {
      super(null, mock(TransactionTemplate.class));
    }

    @Override
    <T> T atomic(Supplier<T> work) {
      return work.get();
    }

    @Override
    J save(String c, String k, J v) {
      docs.put(k, v);
      return v;
    }

    @Override
    J doc(String c, String k) {
      return docs.getOrDefault(k, j());
    }

    @Override
    J one(String sql, Object... args) {
      return active;
    }
  }

  static class Harness extends Governance {
    MemoryDb store = new MemoryDb();
    J rule;
    int opened, closed;

    Harness(String key, double limit) {
      db = store;
      rule =
          j(
              "key",
              key,
              "id",
              "1",
              "rule",
              j(
                  "enabled",
                  true,
                  "threshold",
                  limit,
                  "durationSec",
                  0,
                  "recoverySec",
                  0,
                  "version",
                  1));
    }

    @Override
    List<J> rules(String c) {
      return List.of(rule);
    }

    @Override
    String open(String c, J r, String obj, double value, String detail) {
      store.active = j("id", "" + (++opened), "v", 1);
      return store.active.s("id");
    }

    @Override
    void transition(String c, String id, String action, String reason, String uid, long version) {
      assertEquals("CLOSE", action);
      assertNull(uid);
      store.active = null;
      closed++;
    }
  }

  @Test
  void firstSampleAtThresholdMissingDataAndRearm() {
    Harness h = new Harness("clusterCpuPct", 85.5);
    h.resources("1", j("cpu_pct", 85.5));
    assertEquals(1, h.opened);
    h.resources("1", j("mem_pct", 20));
    assertEquals(0, h.closed);
    h.resources("1", j("cpu_pct", 88));
    assertEquals(1, h.opened);
    h.resources("1", j("cpu_pct", 85.49));
    assertEquals(1, h.closed);
    h.resources("1", j("cpu_pct", 90));
    assertEquals(2, h.opened);
  }

  @Test
  void failedTopologyAndPartialRecovery() {
    Harness h = new Harness("clusterOffline", 1);
    h.offline("1", "UNREACHABLE");
    assertEquals(1, h.opened);
    var partial = List.of(j("alive", true), j("alive", false));
    h.topology("1", partial);
    assertEquals(1, h.closed);
    Harness p = new Harness("clusterPartial", 1);
    p.topology("1", partial);
    assertEquals(1, p.opened);
    p.topology("1", List.of(j("alive", false)));
    assertEquals(0, p.closed);
    p.topology("1", List.of(j("alive", true), j("alive", true)));
    assertEquals(1, p.closed);
  }

  @Test
  void sameMetricUsesSeparateRuleTimersAndLimits() {
    Harness h = new Harness("clusterCpuPct", 80);
    h.resources("1", j("cpu_pct", 56));
    J factory = h.rule;
    h.rule =
        j(
            "key",
            "custom-test",
            "id",
            "2",
            "rule",
            factory.obj("rule").copy().with("threshold", 55, "expressionKey", "clusterCpuPct"));
    h.resources("1", j("cpu_pct", 56));
    assertEquals(1, h.opened);
    assertEquals("LOW", h.store.docs.get("eval.cluster.clusterCpuPct").s("mode"));
    assertEquals("HIGH", h.store.docs.get("eval.cluster.custom-test").s("mode"));
    assertTrue(h.limits("1").isEmpty());
    h.resources("1", j("cpu_pct", 54));
    assertEquals(1, h.closed);
  }

  @Test
  void customRulesKeepInstantConstraintsAndNames() {
    J rule =
        j(
            "expressionKey",
            "clusterOffline",
            "threshold",
            1,
            "severity",
            "CRITICAL",
            "durationSec",
            0,
            "recoverySec",
            0);
    Governance.validateRule("clusterOffline", rule);
    assertThrows(
        Fault.class,
        () -> Governance.validateRule("clusterOffline", rule.copy().with("threshold", 2)));
    assertThrows(
        Fault.class,
        () -> Governance.validateRule("clusterOffline", rule.copy().with("durationSec", 2)));
    assertThrows(Fault.class, () -> Governance.validateRule("nodeOffline", rule));
    List<J> rows = List.of(j("id", "1", "title", "离线告警"));
    assertThrows(Fault.class, () -> Governance.ruleTitle(" 离线告警 ", rows, ""));
    assertThrows(Fault.class, () -> Governance.ruleTitle("  ", rows, ""));
    assertEquals("离线告警", Governance.ruleTitle(" 离线告警 ", rows, "1"));
  }

  @Test
  void pushIsClusterScoped() {
    var signals = new AlertSignals();
    var queue = new ArrayBlockingQueue<AlertChange>(2);
    signals.listeners.add(new AlertSignals.Listener("1", queue));
    signals.committed(new AlertChange("2", "42", "WARNING", "other", null));
    assertTrue(queue.isEmpty());
    signals.committed(new AlertChange("1", "43", "RECOVERY", "ok", null));
    assertEquals("43", queue.remove().incident());
  }
}

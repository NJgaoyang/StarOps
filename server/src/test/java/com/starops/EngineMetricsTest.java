package com.starops;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class EngineMetricsTest {
  Double value(String k, String text) {
    return new EngineMetrics(text).value(EngineMetrics.specs.get(k));
  }

  @Test
  void frontend() {
    String samples =
        """
starrocks_fe_query_latency_ms{quantile="0.99"} 400
starrocks_fe_query_latency_ms{quantile="0.95"} 50
starrocks_fe_query_resource_group_latency{type="99_quantile", name="a"} 20
starrocks_fe_query_resource_group_latency{name="b",type="99_quantile"} 100
starrocks_fe_connection_total 100
starrocks_fe_connection_total{user="a"} 3
starrocks_fe_connection_total{user="b"} 8
jvm_heap_size_bytes{type="used"} 99
jvm_heap_size_bytes{type="max"} 200
starrocks_fe_query_queue_pending 2
""";
    assertEquals(400d, value("fe_p99_ms", samples));
    assertEquals(50d, value("fe_p95_ms", samples));
    assertNull(value("fe_p75_ms", samples));
    assertEquals(100d, value("fe_group_p99_ms", samples));
    assertEquals(11d, value("fe_user_connections", samples));
    assertEquals(49.5d, value("fe_heap_pct", samples));
    assertEquals(2d, value("fe_pending", samples));
    assertNull(value("fe_user_connections", samples + samples));
    assertNull(value("fe_pending", samples + samples));
    assertNull(value("fe_pending", "starrocks_fe_query_queue_pending NaN"));
    assertNull(value("fe_heap_pct", samples.replace("200", "0")));
  }

  @Test
  void backend() {
    String samples =
        """
starrocks_be_network_receive_bytes{device="lo"} 999
starrocks_be_network_receive_bytes{device="eth0"} 10
starrocks_be_network_receive_bytes{device="eth1"} 25
starrocks_be_disks_total_capacity{path="p1"} 200
starrocks_be_disks_avail_capacity{path="p1"} 40
starrocks_be_disks_total_capacity{path="p2"} 300
starrocks_be_disks_avail_capacity{path="p2"} 150
starrocks_be_query_mem_bytes 1048576
""";
    assertEquals(35d, value("be_net_receive_Bps", samples));
    assertEquals(80d, value("be_path_pct", samples));
    assertEquals(1d, value("be_query_mem", samples));
    assertNull(value("be_path_pct", samples.replace("150", "400")));
    assertTrue(EngineMetrics.counter("be_net_receive_Bps"));
    assertTrue(EngineMetrics.counter("fe_query_timeout_rate"));
    assertFalse(EngineMetrics.counter("fe_pending"));
    assertEquals("RESET", Metrics.delta(35, 20, 15000, 15000, true).s("quality"));
  }

  @Test
  void production() {
    Auth auth =
        new Auth(
            null, new Settings(true, "https://example.org", "LIVE", "", "", false, false, true));
    assertThrows(J.Fault.class, () -> auth.local("admin", Auth.DEFAULT_ADMIN_PASSWORD, true));
    for (var spec : EngineMetrics.specs.values())
      assertTrue(spec.n("threshold") <= spec.n("limit"));
  }
}

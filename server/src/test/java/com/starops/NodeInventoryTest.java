package com.starops;

import static com.starops.J.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

class NodeInventoryTest {
  @Test
  void preferReportedIpAndOnlyUseMappedIpForHostnames() {
    assertEquals("192.0.2.102", Desk.displayAddress("192.0.2.102", "192.168.1.1:8040"));
    assertEquals("192.168.1.1", Desk.displayAddress("starrocks-be", "192.168.1.1:8040"));
    assertEquals("starrocks-be", Desk.displayAddress("starrocks-be", "be-alias:8040"));
    assertEquals("starrocks-be", Desk.displayAddress("starrocks-be", null));
  }

  @Test
  void distinguishSourcesAndAvoidAttributingOtherNodesFailures() {
    var statuses =
        List.of(
            j(
                "collector",
                "metrics",
                "kind",
                "FE",
                "target",
                "1",
                "reason",
                "HttpTimeoutException"),
            j(
                "collector",
                "metrics",
                "kind",
                "BE",
                "target",
                "2",
                "reason",
                "HttpTimeoutException"),
            j("collector", "metrics", "kind", "BE", "target", "3"),
            j("collector", "host_metrics", "reason", "NO_HOST_MAPPING"));
    assertEquals("当前 FE 指标端点访问超时", Metrics.missingReason(statuses, false, "FE", "cluster", "空"));
    assertEquals("当前 BE 指标端点访问超时", Metrics.missingReason(statuses, false, "BE", "2", "空"));
    assertEquals("空", Metrics.missingReason(statuses, false, "BE", "cluster", "空"));
    assertEquals("空", Metrics.missingReason(statuses, false, "BE", "3", "空"));
    assertEquals("未配置物理主机采集源", Metrics.missingReason(statuses, true, "", "cluster", "空"));
  }
}

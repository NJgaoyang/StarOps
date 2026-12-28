package com.starops;

import static com.starops.J.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import org.junit.jupiter.api.Test;

class FleetTest {
  @Test
  void localScope() {
    Properties p = new Properties();
    p.setProperty("network", "172.29.85");
    var d = new ManagedDocker("demo", p);
    assertEquals(11, d.slot("172.29.85.11"));
    assertEquals("sp-demo-be22", d.node(22));
    for (String address :
        List.of("172.29.80.21", "172.29.85.100", "172.29.85.20", "172.29.85.011", "172.29.85.1"))
      assertThrows(Fault.class, () -> d.slot(address));
    p.setProperty("network", "10.11.12");
    assertThrows(Fault.class, () -> new ManagedDocker("demo", p));
  }

  @Test
  void names() {
    assertEquals("节点状态", Notifications.topicName("NODE"));
    assertEquals("资源使用", Notifications.topicName("RESOURCE"));
    assertThrows(Fault.class, () -> FleetTarget.actionName("UNDEFINED"));
    assertTrue(FleetTarget.auth("ASSIGN"));
    assertFalse(FleetTarget.auth("UPGRADE"));
  }
}

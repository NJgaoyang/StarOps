package com.starops;

import static com.starops.J.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.*;
import org.junit.jupiter.api.Test;

class HostAccessTest {
  private final List<J> nodes = new ArrayList<>(), targets = new ArrayList<>();
  private final J ssh =
      j(
          "mode",
          "PASSWORD",
          "user",
          "monitor",
          "port",
          2222,
          "secret",
          "sample",
          "targets",
          targets);
  private final J request = j("hostAccess", ssh, "auditDir", "/data/fe/log/fe.audit.log");
  private final WebMonitor.Verified v =
      new WebMonitor.Verified(
          new WebMonitor.Account(List.of("192.0.2.99:9031"), j(), "Asia/Shanghai"),
          nodes,
          "3",
          j());

  HostAccessTest() {
    for (int i = 1; i <= 6; i++) {
      String host = "192.0.2." + i;
      nodes.add(j("kind", i <= 3 ? "FE" : "BE", "host", host));
      targets.add(
          j("host", host, "address", host + ":2222", "fingerprint", "SHA256:" + "a".repeat(43)));
    }
  }

  @Test
  void sharedCredentialsForThreeFeAndThreeBe() {
    List<J> hosts = HostAccess.prepare(v, request, List.of());
    assertEquals(6, hosts.size());
    for (int i = 0; i < 6; i++) {
      J h = hosts.get(i);
      assertEquals("monitor", h.s("user"));
      assertEquals(i < 3, h.b("auditEnabled"));
      assertEquals(i < 3 ? "/data/fe/log" : "", h.s("auditDir"));
    }
    var updated = HostAccess.prepare(v, j("auditDir", "/other/log/"), hosts);
    assertEquals("/other/log", updated.getFirst().s("auditDir"));
    assertEquals("/data/fe/log", hosts.getFirst().s("auditDir"));
    assertEquals("sample", updated.getFirst().s("secret"));
    assertThrows(Fault.class, () -> HostAccess.prepare(v, j("auditDir", "/missing"), List.of()));
  }

  @Test
  void changesRequireNewConfirmation() {
    targets.getFirst().with("address", "192.0.2.80:22");
    assertThrows(Fault.class, () -> HostAccess.prepare(v, request, List.of()));
    targets.removeFirst();
    assertThrows(Fault.class, () -> HostAccess.prepare(v, request, List.of()));
    assertThrows(Fault.class, () -> HostAccess.prepare(v, j("auditDir", "/a/../b"), List.of()));
  }

  @Test
  void sameHostOneLogin() {
    nodes.getLast().with("host", "192.0.2.1");
    targets.removeLast();
    assertEquals(5, HostAccess.prepare(v, request, List.of()).size());
  }
}

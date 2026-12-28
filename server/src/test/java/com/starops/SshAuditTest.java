package com.starops;

import static com.starops.J.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;

class SshAuditTest {
  @Test
  void acceptsOnlyLiteralDirectories() {
    assertEquals("", SshAudit.directory(""));
    assertEquals("/data/StarRocks-3.3/fe/log", SshAudit.directory("/data/StarRocks-3.3/fe/log/"));
    for (String d :
        List.of(
            "/",
            "fe/log",
            "/data/../etc",
            "/data/log/*",
            "/data/./fe",
            "/data/fe;echo",
            "/data/log?",
            "/data/$HOME")) assertThrows(Fault.class, () -> SshAudit.directory(d));
  }

  @Test
  void completeUtf8RecordsAndIndependentOrigins() {
    long t = now();
    String line =
        "[query] |Timestamp="
            + t
            + "|QueryId="
            + UUID.randomUUID()
            + "|IsQuery=true|State=EOF|Time=17|Stmt=select 中文 from activity|Digest=\n";
    byte[] data = (line + line.substring(0, 90)).getBytes(StandardCharsets.UTF_8);
    int length = line.getBytes(StandardCharsets.UTF_8).length;
    assertEquals(length, SshAudit.align(data));
    assertThrows(Fault.class, () -> SshAudit.align(new byte[128]));
    for (String id : List.of("1", "2", "3")) {
      var parsed = AuditReader.parseLines(id, data, data.length, t);
      assertEquals(length, parsed.end());
      assertEquals(1, parsed.rows().size());
      J event = parsed.rows().getFirst();
      assertEquals(id, event.s("feNodeId"));
      assertEquals(17, event.n("durationMs"));
      assertEquals("select 中文 from activity", event.s("sql"));
      assertTrue(AuditReader.parseLines(id, data, data.length, t + 1).rows().isEmpty());
    }
  }

  @Test
  void optInPerFeOnlyAndReuseSavedSecret() {
    var sources = spy(new Sources(null, null, null));
    List<J> nodes =
        List.of(
            j("kind", "FE", "host", "a"),
            j("kind", "FE", "host", "b"),
            j("kind", "BE", "host", "c"));
    doReturn(nodes).when(sources).inventory("1");
    J previous =
        j(
            "host",
            "a",
            "address",
            "a:22",
            "user",
            "monitor",
            "mode",
            "PASSWORD",
            "fingerprint",
            "SHA256:" + "A".repeat(43),
            "secret",
            "private");
    J old = j("hosts", List.of(previous));
    J a = previous.only("host address user mode fingerprint");
    J b = j("host", "b", "mode", "OFF"), be = j("host", "c", "mode", "OFF");
    J input = j("nodes", nodes, "hosts", List.of(a, b, be));
    assertFalse(sources.draft("1", input, old).list("hosts").getFirst().b("auditEnabled"));
    a.with("auditEnabled", true, "auditDir", "/opt/fe/log/");
    J result = sources.draft("1", input, old).list("hosts").getFirst();
    assertEquals("private", result.s("secret"));
    assertEquals("/opt/fe/log", result.s("auditDir"));
    be.merge(previous).with("host", "c", "auditEnabled", true);
    assertThrows(Fault.class, () -> sources.draft("1", input, old));
    be.with("auditEnabled", false);
    b.merge(previous).with("host", "b", "auditEnabled", true, "auditDir", "/opt/fe/log");
    assertThrows(Fault.class, () -> sources.draft("1", input, old));
  }

  @Test
  void localMountTakesPrecedence() {
    PollScheduler scheduler = new PollScheduler();
    J logs = j("11", "FE 审计日志");
    var nodes =
        List.of(j("id", "11", "kind", "FE", "host", "a"), j("id", "12", "kind", "BE", "host", "a"));
    assertTrue(
        scheduler
            .remoteAudit(
                "1", nodes, j("hosts", List.of(j("host", "a", "auditEnabled", true))), logs)
            .isEmpty());
    assertEquals("FE 审计日志", logs.s("11"));
  }
}

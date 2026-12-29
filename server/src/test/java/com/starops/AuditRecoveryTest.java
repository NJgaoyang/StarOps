package com.starops;

import static com.starops.J.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.io.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class AuditRecoveryTest {
  static String line(String sql) {
    return "[query] |Timestamp=1798512000000|QueryId="
        + UUID.randomUUID()
        + "|IsQuery=true|State=EOF|Time=17|Stmt="
        + sql
        + "|Digest=\n";
  }

  @Test
  void utf8AcrossBlocksAndFollowingLine() throws Exception {
    String sql = "select " + "中".repeat(800000);
    String first = line(sql);
    byte[] data = (first + line("select 2")).getBytes(UTF_8);
    var parsed =
        AuditReader.readWindow(new ByteArrayInputStream(data), data.length, false).parse("2240", 0);
    assertEquals(first.getBytes(UTF_8).length, parsed.end());
    assertEquals(sql, parsed.rows().getFirst().s("sql"));
  }

  @Test
  void waitForTerminatorAndRejectShortReads() throws Exception {
    byte[] data = new byte[AuditReader.MAX_LINE + 1];
    int n = data.length - 1;
    var partial = AuditReader.readWindow(new ByteArrayInputStream(data), n, false);
    assertEquals(0, partial.parse("2240", 0).end());
    data[n] = '\n';
    assertEquals(
        n + 1,
        AuditReader.readWindow(new ByteArrayInputStream(data), n + 1, false)
            .parse("2240", 0)
            .end());
    assertThrows(
        EOFException.class,
        () -> AuditReader.readWindow(new ByteArrayInputStream(new byte[1]), 5, false));
  }

  @Test
  void discardOneRecordAcrossPollsWithoutParsingSuffix() throws Exception {
    byte[] huge = new byte[AuditReader.MAX_LINE + 1];
    var w = AuditReader.readWindow(new ByteArrayInputStream(huge), huge.length, false);
    assertTrue(w.oversized());
    assertTrue(w.skipping());
    assertEquals(huge.length, w.consumed());
    byte[] tail = (line("select fake") + line("select real")).getBytes(UTF_8);
    var skipped = AuditReader.readWindow(new ByteArrayInputStream(tail), tail.length, w.skipping());
    assertFalse(skipped.skipping());
    assertFalse(skipped.oversized());
    int at = skipped.consumed();
    var next =
        AuditReader.readWindow(
            new ByteArrayInputStream(tail, at, tail.length - at), tail.length - at, false);
    assertEquals("select real", next.parse("2240", 0).rows().getFirst().s("sql"));
  }

  @Test
  void ongoingGapUsesOneIdentityAndASeparateRecovery() {
    Db db = mock(Db.class);
    var service = new Notifications(db, new Settings(false, "", "LIVE", "", "", true, false, true));
    when(db.atomic(any()))
        .thenAnswer(i -> ((java.util.function.Supplier<?>) i.getArgument(0)).get());
    when(db.doc("2", "ding"))
        .thenReturn(
            j(
                "enabled",
                true,
                "secretConfigured",
                true,
                "topics",
                List.of("NODE"),
                "levels",
                List.of("CRITICAL", "RECOVERY")));
    when(db.doc("2", "silence")).thenReturn(j());
    J gap = j("id", 55, "code", "SSH_READ", "name", "test", "failures", 2);
    when(db.one(contains("from collector_gap"), any(Object[].class))).thenReturn(gap);
    service.collector("2", "audit", "2240", false);
    verify(db, never()).run(anyString(), any(Object[].class));
    gap.with("failures", 634);
    service.collector("2", "audit", "2240", false);
    when(db.one(contains("from notify_outbox"), any(Object[].class)))
        .thenReturn(j("state", "SENT"));
    service.collector("2", "audit", "2240", false);
    service.collector("2", "audit", "2240", true);
    for (String key : List.of("collector-55", "collector-55-recovered"))
      verify(db)
          .run(
              startsWith("insert into notify_outbox"),
              eq("2"),
              eq(hash(key)),
              eq("NODE"),
              eq(key),
              anyString(),
              eq("PENDING"),
              any(),
              isNull());
  }
}

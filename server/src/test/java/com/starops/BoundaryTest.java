package com.starops;

import static com.starops.J.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.jcraft.jsch.*;
import java.io.ByteArrayInputStream;
import java.time.ZoneId;
import java.util.*;
import org.junit.jupiter.api.Test;

class BoundaryTest {
  @Test
  void pathAndMask() throws Exception {
    String path = "/opt/starrocks/fe/log/fe.log";
    var s = mock(ChannelSftp.class);
    var a = mock(SftpATTRS.class);
    when(s.realpath(path)).thenReturn(path);
    when(s.lstat(path)).thenReturn(a);
    when(s.stat(path)).thenReturn(a);
    when(a.isReg()).thenReturn(true);
    byte[] data =
        "2026-01-01 INFO select privatefield\n detail123\n2026-01-01 ERROR token=forbidden\nI0101 ok\n"
            .getBytes();
    when(a.getSize()).thenReturn((long) data.length);
    when(s.get(path, null, 0L)).thenAnswer(i -> new ByteArrayInputStream(data));
    var entries = Hosts.readLog(s, path);
    assertEquals(3, entries.size());
    var csv = Api.csv(entries);
    for (String value : List.of("privatefield", "detail123", "forbidden"))
      assertFalse(csv.contains(value));
    assertTrue(csv.contains("已脱敏"));
    assertTrue(csv.contains("ERROR"));
    assertThrows(Fault.class, () -> Hosts.readLog(s, path + "/../other"));
    when(a.isLink()).thenReturn(true);
    assertThrows(Fault.class, () -> Hosts.readLog(s, path));
    when(a.isLink()).thenReturn(false);
    when(s.realpath(path)).thenReturn(path, "/tmp/replaced");
    assertThrows(Fault.class, () -> Hosts.readLog(s, path));
    assertEquals(csv, Api.csv(entries));
    for (String p : List.of("=", "+", "-", "@"))
      assertTrue(Api.csv(List.of(j("cell", "  " + p + "test"))).contains("\"'  " + p));
    System.out.println(
        "T25 T26 T57 T69 fake SFTP: symlink, traversal and path change denied,"
            + " SQL/token/continuation masked, frozen CSV and formula escaping");
  }

  @Test
  void versionsAndClock() {
    var plan = Queries.parsePlan("0:OlapScanNode", "3.3.5-other");
    assertEquals("TEXT", plan.s("kind"));
    assertTrue(plan.list("nodes").isEmpty());
    String line =
        "[query] |Timestamp=1704067200000|QueryId="
            + UUID.randomUUID()
            + "|IsQuery=true|State=EOF|Time=5000";
    var r = AuditReader.decode(line);
    assertEquals(
        ms(StarRocks3322Adapter.instant("2024-01-01 08:00:00", ZoneId.of("Asia/Shanghai"))),
        ms(r.s("startedAt")));
    assertEquals(5000, ms(r.s("finishedAt")) - ms(r.s("startedAt")));
    assertNull(AuditReader.decode(line.replace("[query]", "[slow_query]")));
    System.out.println(
        "T15 T16 T18 unknown build text-only, Shanghai == UTC epoch, 5000 ms, native slow stream"
            + " excluded from normal audit");
  }

  @Test
  void ambiguity() {
    for (String s : List.of("PREPARED", "COMMITED", "RUNNING"))
      assertEquals("WAIT", WorkloadControl.status(List.of(j("state", s))));
    assertEquals("UNKNOWN", WorkloadControl.status(List.of()));
    assertEquals("UNKNOWN", WorkloadControl.status(List.of(j("state", "NEW"))));
    assertEquals(
        "UNKNOWN", WorkloadControl.status(List.of(j("state", "SUCCESS"), j("state", "SUCCESS"))));
    assertEquals("VERIFIED", WorkloadControl.status(List.of(j("state", "FINISHED"))));
    assertEquals("FAILED", WorkloadControl.status(List.of(j("state", "FAILED"))));
    System.out.println("T21 T52 unknown, duplicate, committed, pending, failed, terminal evidence");
  }
}

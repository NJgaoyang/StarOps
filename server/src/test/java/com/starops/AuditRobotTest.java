package com.starops;

import static com.starops.J.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AuditRobotTest {
  @TempDir Path dir;

  @Test
  void auditIncludesFastFailedAndNonQuery() {
    String header = "[query] |Timestamp=1798166594885|Time=0|QueryId=" + UUID.randomUUID();
    J failed =
        AuditReader.decode(
            header + "|IsQuery=false|State=ERR|Stmt=select missing from activity|Digest=");
    assertEquals("FAILED", failed.s("state"));
    assertEquals(0, failed.n("durationMs", -1));
    J update =
        AuditReader.decode(
            header
                + "|IsQuery=false|State=OK|Stmt=update activity set k='private' where"
                + " id=1|Digest=");
    assertEquals("SUCCESS", update.s("state"));
    assertEquals("update activity set k=? where id=?", Queries.mask(update.s("sql")));
    assertNull(AuditReader.decode(header.replace("[query]", "[slow_query]")));
    assertTrue(
        Queries.searchSql(Queries.mask("select count(1) from activity LIMIT 100"))
            .contains(Queries.searchTerm("SELECT COUNT(1) FROM activity;")));
    assertFalse(Queries.mask("SET PASSWORD = 'private'").contains("private"));
  }

  @Test
  void searchMatchesMaskedFunctionsWithoutChangingIds() {
    assertEquals("count(?)", Queries.searchTerm("count(1)"));
    assertEquals("count(?)", Queries.searchTerm(" COUNT ( 1 );"));
    assertEquals("sum(?)", Queries.searchTerm("sum(12.5)"));
    assertEquals("count(*)", Queries.searchTerm("count(*)"));
    assertEquals("1234", Queries.searchTerm("1234"));
    assertEquals("select ?", Queries.searchTerm("SELECT 42"));
  }

  @Test
  void robotRetentionAndEncryption() throws Exception {
    Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
    Settings cfg = new Settings(false, "", "LIVE", "", dir.toString(), true, false, false);
    Db db = mock(Db.class);
    List<J> saved = new ArrayList<>();
    when(db.save(eq("1"), eq("ding"), any(J.class)))
        .thenAnswer(
            i -> {
              J r = i.getArgument(2);
              saved.add(r);
              return r;
            });
    var service = new Notifications(db, cfg);
    service.vault = new WebMonitor(db, cfg, null);
    J settings =
        j(
            "name",
            "应用通知",
            "authMode",
            "NONE",
            "provider",
            "WEBHOOK",
            "enabled",
            true,
            "version",
            0,
            "topics",
            List.of("NODE"),
            "levels",
            List.of("WARNING"));
    var view =
        service.save("1", settings.copy().with("webhook", Notifications.WEBHOOK + "fakeonly"), j());
    assertTrue(view.b("webhookConfigured"));
    assertFalse(json(view).contains("fakeonly"));
    assertFalse(json(saved.getFirst()).contains("fakeonly"));
    service.save("1", settings.copy().with("version", 1, "name", "其他通知"), saved.getFirst());
    J state = saved.getLast();
    var request =
        Notifications.buildRequest(
            "1", "1", state, j("text", "测试", "test", true), service.robot("1", state));
    assertEquals(Notifications.WEBHOOK + "fakeonly", request.uri().toString());
    assertEquals("POST", request.method());
    assertThrows(Fault.class, () -> service.robot("2", state));
    for (String url :
        List.of(
            "https://other.invalid/robot/send?access_token=x",
            Notifications.WEBHOOK + "x&redirect=y",
            Notifications.WEBHOOK)) assertThrows(Fault.class, () -> Notifications.access(url));
    service.save(
        "1",
        settings
            .copy()
            .with(
                "version",
                2,
                "webhook",
                Notifications.WEBHOOK + "otherdummy",
                "authMode",
                "SIGNED",
                "signSecret",
                "SECdemo"),
        state);
    J signed = saved.getLast();
    assertFalse(json(signed).contains("SECdemo"));
    assertTrue(
        Notifications.buildRequest("1", "1", signed, j("text", "测试"), service.robot("1", signed))
            .uri()
            .toString()
            .startsWith(Notifications.WEBHOOK + "otherdummy&timestamp="));
  }
}

package com.starops;

import static com.starops.J.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.jcraft.jsch.*;
import java.io.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.*;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.*;

/** Only run against a disposable, empty MySQL schema on the loopback test port. */
@EnabledIfEnvironmentVariable(named = "STAROPS_RECOVERY_IT", matches = "1")
class AuditRecoveryIT {
  @Test
  void resumeExistingSftpCheckpoint() throws Exception {
    var ds =
        new DriverManagerDataSource(
            "jdbc:mysql://127.0.0.1:31932/test1932?allowPublicKeyRetrieval=true&useSSL=false",
            "regression",
            System.getenv("STAROPS_RECOVERY_PASSWORD"));
    assertEquals(
        0,
        new JdbcTemplate(ds)
            .queryForObject(
                "select count(*) from information_schema.tables where table_schema=database()",
                Integer.class));
    org.flywaydb.core.Flyway.configure().dataSource(ds).load().migrate();
    var db =
        new Db(new JdbcTemplate(ds), new TransactionTemplate(new DataSourceTransactionManager(ds)));
    db.run(
        "insert into sr_cluster"
            + " values(2,'test','test','test','test',null,null,'Asia/Shanghai','[]','DIRECT','{}',1,0,1,'2026-01-01',now(),0)");
    var cfg = new Settings(false, "", "LIVE", "", "", true, false, false);
    var reader = new AuditReader(db, new Queries(db, cfg), cfg);
    var ps = new PollScheduler();
    ps.db = db;
    ps.notifications = new Notifications(db, cfg);
    db.save(
        "2",
        "ding",
        j(
            "enabled",
            true,
            "secretConfigured",
            true,
            "topics",
            List.of("NODE"),
            "levels",
            List.of("CRITICAL", "RECOVERY")));
    long start = 55396505;
    byte[] data =
        (AuditRecoveryTest.line("select " + "x".repeat(3000000))
                + "z".repeat(16500000)
                + "\n"
                + AuditRecoveryTest.line("select 123"))
            .getBytes();
    ChannelSftp ch = mock(ChannelSftp.class);
    var attr = mock(SftpATTRS.class);
    when(attr.isReg()).thenReturn(true);
    when(attr.getSize()).thenReturn(start + data.length);
    when(ch.lstat(anyString())).thenReturn(attr);
    when(ch.realpath(anyString())).thenAnswer(i -> i.getArgument(0));
    when(ch.get(anyString(), isNull(), anyLong()))
        .thenAnswer(
            i -> {
              long at = i.getArgument(2);
              if (at == 0) return new ByteArrayInputStream(new byte[128]);
              int pos = (int) (at - start);
              return new ByteArrayInputStream(data, pos, data.length - pos);
            });
    db.save(
        "2",
        "ssh.audit.2240",
        j("source", "same", "prefix", hex(new byte[128]), "length", 128, "offset", start));
    for (int i = 0; i < 5; i++) ps.mark("2", "audit", "2240", "AUDIT_LINE_LONG");
    assertEquals(1, db.count("select count(*) from notify_outbox where state_code='PENDING'"));
    for (int i = 0; i < 3; i++) {
      new SshAudit(ch, j("auditDir", "/audit")).scan(reader, "2", "2240", "same");
      J doc = db.doc("2", "ssh.audit.2240");
      if (i == 0) {
        assertTrue(doc.b("skipLong"));
        assertTrue(doc.n("offset") > start);
      }
      ps.mark("2", "audit", "2240", null);
    }
    assertEquals(start + data.length, db.doc("2", "ssh.audit.2240").n("offset"));
    assertEquals(2, db.count("select count(*) from query_exec"));
    assertEquals(
        1,
        db.count(
            "select count(*) from collector_gap where collector_key='audit_file' and"
                + " reason_code='AUDIT_LINE_LONG'"));
    assertEquals(0, db.count("select count(*) from collector_gap where ended_at is null"));
    assertEquals(2, db.count("select count(*) from notify_outbox where state_code='PENDING'"));
    assertEquals(
        0, db.count("select failure_count from collector_state where collector_key='audit'"));
    assertEquals(
        1,
        db.count(
            "select count(*) from notify_outbox where payload_masked->>'$.severity'='CRITICAL'"));
    assertEquals(
        1,
        db.count(
            "select count(*) from notify_outbox where payload_masked->>'$.severity'='RECOVERY'"));
  }
}

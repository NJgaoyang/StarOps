package com.starops;

import static com.starops.J.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.sql.*;
import java.time.*;
import org.junit.jupiter.api.Test;

class BeijingTimeTest {
  @Test
  void databaseAndLegacyInputsAgreeAtMidnight() {
    String stamp = "2027-01-01T00:00:00.123+08:00";
    long epoch = ms("2026-12-31T16:00:00.123Z");
    assertEquals(epoch, ms(stamp));
    assertEquals(stamp, iso(epoch));
    assertEquals(stamp, date(ts(epoch)));
    assertEquals(stamp, date(LocalDateTime.parse("2027-01-01T00:00:00.123")));
    assertEquals(stamp, StarRocks3322Adapter.instant("2026-12-31 16:00:00.123", ZoneOffset.UTC));
    assertNull(date(null));
  }

  @Test
  void previousQueryKeysStillDeduplicate() {
    J old = j("queryId", "123", "startedAt", "2026-12-31T16:00:00Z");
    J converted = old.copy().with("startedAt", "2027-01-01T00:00:00+08:00");
    assertArrayEquals(Queries.eventKey(old), Queries.eventKey(converted));
    assertEquals(Queries.fingerprint(old, "q"), Queries.fingerprint(converted, "q"));
    assertTrue(converted.s("startedAt").endsWith("+08:00"));
  }

  @Test
  void rollsBackAllTablesOnFailure() throws Exception {
    Connection c = mock(Connection.class);
    Statement s = mock(Statement.class);
    when(c.createStatement()).thenReturn(s);
    when(c.getAutoCommit()).thenReturn(true);
    when(s.executeQuery(anyString())).thenReturn(mock(ResultSet.class));
    when(s.executeUpdate(startsWith("update `metric_point`"))).thenThrow(new SQLException("full"));
    assertThrows(SQLException.class, () -> V8__Beijing_time.convert(c));
    verify(c).rollback();
    verify(s).execute("SET time_zone = '+08:00'");
    verify(c, never()).commit();
    verify(c).setAutoCommit(true);
  }
}

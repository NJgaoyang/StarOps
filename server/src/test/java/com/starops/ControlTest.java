package com.starops;

import static com.starops.J.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import org.junit.jupiter.api.Test;

class ControlTest {
  J event(String sql, String client, long t) {
    return j("account", "test", "sql", sql, "auditClient", client, "startedAt", iso(t));
  }

  @Test
  void markerIsScopedToTheBeginning() {
    for (String text :
        List.of(
            "SHOW FRONTENDS",
            "SET NAMES utf8mb4",
            "select count(1) from activity",
            "select '" + SqlSource.MARKER + "'"))
      assertEquals("BUSINESS", SqlSource.classify(j("sql", text)));
    assertEquals("COLLECTOR", SqlSource.classify(j("sql", SqlSource.MARKER + " SHOW FRONTENDS")));
    assertEquals(SqlSource.predicate(j("sqlScope", "BUSINESS")), SqlSource.predicate(j()));
    assertThrows(Fault.class, () -> SqlSource.predicate(j("sqlScope", "bad")));
  }

  @Test
  void maskKeepsTableReadsAndWritesDistinctFromConnectionChecks() {
    assertEquals("select ?", Queries.mask("/* ping */ select   1"));
    assertEquals("SELECT ? ;", Queries.mask("SELECT 'ok' ;"));
    assertEquals("select ? from t", Queries.mask("select 1 from t"));
    assertEquals("select count(?) from t", Queries.mask("select count(1) from t"));
    assertEquals("select ? as ok", Queries.mask("select 1 as ok"));
    assertEquals("insert into t values (?)", Queries.mask("insert into t values (42)"));
    assertEquals("delete from t where id=?", Queries.mask("delete from t where id=7"));
    assertEquals("", SqlSource.predicate(j("sqlScope", "ALL")));
  }

  @Test
  void setupRequiresSameSessionAndTime() {
    List<J> rows =
        List.of(
            event("SET NAMES utf8mb4", "local:1", 0),
            event("SET NAMES utf8mb4", "local:2", 4000),
            event("SET NAMES utf8mb4", "local:1", 4000),
            event(SqlSource.MARKER + " SHOW BACKENDS", "local:1", 4100));
    SqlSource.correlate(rows);
    assertEquals(
        List.of("BUSINESS", "BUSINESS", "INFERRED", "COLLECTOR"),
        rows.stream().map(SqlSource::classify).toList());
  }

  J sample(String at, long count) {
    return j(
        "at",
        at,
        "tables",
        List.of(j("name", "a", "rowCount", count, "totalBytes", 10 * count)),
        "rowCount",
        count,
        "totalBytes",
        count * 10);
  }

  @Test
  void yesterdayIsBeijingDayAndNeverInvented() {
    J a = Metadata.compare(j(), sample("2026-12-24T15:59:00Z", 9));
    assertFalse(a.containsKey("bytesChange"));
    J b = Metadata.compare(a, sample("2026-12-24T16:00:00Z", 12));
    assertEquals(30, b.n("bytesChange"));
    J c = Metadata.compare(parse(json(b)), sample("2026-12-24T16:15:00Z", 5));
    assertEquals(-4, c.list("tables").getFirst().n("rowsChange"));
    assertEquals(2, c.list("trend").size());
    assertFalse(Metadata.compare(c, sample("2026-12-27T00:00:00Z", 5)).containsKey("rowsChange"));
  }
}

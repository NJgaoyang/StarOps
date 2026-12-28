package com.starops;

import static com.starops.J.*;

import java.util.*;
import java.util.stream.*;

/** Keep the ordered execution IDs in the page snapshot, not a full SQL string and JSON per row. */
final class QueryIndex extends AbstractList<J> {
  private final long[] ids;
  final List<J> counts;

  private record Item(long id, String state, long duration, long template) {
    boolean slow(J p) {
      return Queries.terminal(state)
          && duration >= p.n("slowThresholdMs", 5000)
          && in(p.s("outcome", "SUCCESS"), "ALL", state);
    }

    boolean failed() {
      return in(state, "FAILED", "TIMEOUT", "CANCELLED");
    }
  }

  public int size() {
    return ids.length;
  }

  public J get(int i) {
    return j("id", Long.toString(ids[i]));
  }

  private QueryIndex(List<Item> rows) {
    ids = rows.stream().mapToLong(Item::id).toArray();
    counts =
        rows.stream()
            .collect(Collectors.groupingBy(Item::state, Collectors.counting()))
            .entrySet()
            .stream()
            .map(e -> j("key", e.getKey(), "count", e.getValue()))
            .toList();
  }

  static QueryIndex load(Queries queries, Request x, String coverage) {
    valid(x.grant.s("scopeMode").equals("ALL"));
    J p = x.p;
    StringBuilder where =
        new StringBuilder(
            " where cluster_id=? and started_at>=? and started_at<? and state_code<>'RUNNING'");
    where.append(SqlSource.predicate(p));
    List<Object> args = new ArrayList<>(List.of(x.c, ts(x.from()), ts(x.to())));
    Map.of(
            "account",
            "account_name",
            "db",
            "db_name",
            "state",
            "state_code",
            "origin",
            "origin_label",
            "templateId",
            "template_id",
            "queryId",
            "query_id",
            "digest",
            "source_flags->>'$.digest'",
            "feNodeId",
            "fe_node_id")
        .forEach(
            (k, col) -> {
              if (!p.s(k).isEmpty()) {
                where.append(" and ").append(col).append("=?");
                args.add(p.s(k));
              }
            });
    if (p.n("minDurationMs") > 0) {
      where.append(" and duration_ms>=?");
      args.add(p.n("minDurationMs"));
    }
    if (!p.s("q").isBlank()) {
      String term = p.s("q").strip().toLowerCase(Locale.ROOT);
      where.append(
          " and (locate(?,lower(concat_ws('"
              + " ',query_id,account_name,db_name,source_flags->>'$.digest',origin_label,fe_node_id,sql_masked)))>0"
              + " or locate(?,replace(lower(sql_masked),' ',''))>0)");
      args.add(term);
      args.add(Queries.searchTerm(term).replace(" ", ""));
    }
    String sort = p.s("sort", "START_DESC");
    String order = sort.startsWith("DURATION") ? "duration_ms is null,duration_ms" : "started_at";
    order += sort.endsWith("_ASC") ? " asc,id" : " desc,id";
    var rows =
        queries.db.sql.query(
            "select id,state_code,ifnull(duration_ms,-1),template_id from query_exec"
                + where
                + " order by "
                + order,
            (rs, i) -> new Item(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getLong(4)),
            args.toArray());
    var timed =
        rows.stream()
            .filter(r -> r.duration >= 0 && Queries.terminal(r.state))
            .mapToLong(Item::duration)
            .sorted()
            .toArray();
    var slow = rows.stream().filter(r -> r.slow(p)).mapToLong(Item::duration).summaryStatistics();
    x.cohort =
        j(
            "history",
            rows.size(),
            "running",
            queries.filtered(x, true).size(),
            "templates",
            rows.stream()
                .filter(r -> r.duration >= 0 && r.template > 0)
                .mapToLong(Item::template)
                .distinct()
                .count(),
            "failedOrCancelled",
            rows.stream().filter(Item::failed).count(),
            "slow",
            slow.getCount(),
            "asOf",
            time(),
            "partial",
            true,
            "coverage",
            coverage);
    if (timed.length > 0) x.cohort.with("p95Ms", timed[(int) Math.ceil(timed.length * .95) - 1]);
    if (slow.getCount() > 0)
      x.cohort.with(
          "slowAvgMs", slow.getAverage(), "slowMaxMs", slow.getMax(), "slowSumMs", slow.getSum());
    return new QueryIndex(
        switch (p.s("view")) {
          case "SLOW" -> rows.stream().filter(r -> r.slow(p)).toList();
          case "FAILURES" -> rows.stream().filter(Item::failed).toList();
          default -> rows;
        });
  }
}

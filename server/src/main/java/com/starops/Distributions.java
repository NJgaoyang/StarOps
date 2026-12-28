package com.starops;

import static com.starops.J.*;
import static com.starops.StarRocks3322Adapter.*;

import java.sql.Connection;
import java.util.*;

/**
 * Approved producer supplies exact completed counts by millisecond, per FE and closed 15s interval.
 */
final class Distributions {
  static final int WIDTH = 15000;

  static long rank(SortedMap<Long, Long> counts) {
    long total = counts.values().stream().reduce(0L, Math::addExact);
    valid(total > 0);
    long target = total - total / 20;
    for (var e : counts.entrySet()) if ((target -= e.getValue()) <= 0) return e.getKey();
    throw fail(422, "缺少可验证分布");
  }

  static void merge(Map<Long, Long> into, J bins) {
    bins.forEach(
        (k, v) -> {
          valid(k.matches("0|[1-9][0-9]{0,11}") && bins.n(k) > 0);
          into.merge(Long.parseLong(k), bins.n(k), Math::addExact);
        });
  }

  static J combine(List<J> rows, Set<String> fe) {
    Map<Long, Long> bins = new TreeMap<>();
    Set<String> seen = new HashSet<>();
    for (J row : rows) {
      valid(row.b("complete") && row.containsKey("sample_count") && seen.add(row.s("engine_id")));
      J dist = row.obj("bins");
      valid(
          row.containsKey("bins")
              && dist.keySet().stream().map(dist::n).reduce(0L, Math::addExact)
                  == row.n("sample_count"));
      merge(bins, dist);
    }
    valid(!fe.isEmpty() && seen.equals(fe));
    J result = j();
    bins.forEach((ms, n) -> result.with("" + ms, n));
    return result;
  }

  static void collect(Db db, String c, Connection conn, String source, List<J> nodes)
      throws Exception {
    String[] names = source.split("[.]");
    valid(names.length == 2);
    Set<String> fe = new TreeSet<>();
    nodes.stream().filter(n -> n.s("kind").equals("FE")).forEach(n -> fe.add(n.s("engineId")));
    long end = now() / WIDTH * WIDTH;
    var rows =
        query(
            conn,
            "select start_ms,engine_id,complete,sample_count,bins from "
                + ident(names[0])
                + "."
                + ident(names[1])
                + " where start_ms>="
                + (end - 900000)
                + " and start_ms<"
                + end
                + " order by start_ms desc limit 5000");
    var groups = new TreeMap<Long, List<J>>();
    for (J row : rows) groups.computeIfAbsent(row.n("start_ms"), k -> new ArrayList<>()).add(row);
    boolean complete = !groups.isEmpty();
    String reason = groups.isEmpty() ? "已接入，最近 15 分钟没有样本" : "";
    for (var entry : groups.entrySet()) {
      long t = entry.getKey();
      valid(t % WIDTH == 0 && t < end && t >= end - 900000);
      J bins;
      try {
        bins = combine(entry.getValue(), fe);
      } catch (RuntimeException e) {
        db.run("delete from latency_distribution where cluster_id=? and bucket_at=?", c, ts(t));
        var actual = new HashSet<String>();
        entry.getValue().forEach(a -> actual.add(a.s("engine_id")));
        reason = actual.equals(fe) ? "时间桶未闭合或样本计数不一致" : "缺少 FE 或拓扑不一致";
        complete = false;
        continue;
      }
      db.run(
          "replace into latency_distribution values(?,?,?,?,?)",
          c,
          ts(t),
          hash(json(fe)),
          bins.keySet().stream().map(bins::n).reduce(0L, Math::addExact),
          json(bins));
    }
    db.save(c, "distributionQuality", j("reason", reason));
    valid(complete);
  }

  static List<J> buckets(Db db, String c, long from, long to, long step) {
    List<J> result = new ArrayList<>();
    long start = (from + WIDTH - 1) / WIDTH * WIDTH;
    long end = to / WIDTH * WIDTH;
    Map<Long, Long> counts = new TreeMap<>();
    long idx = -1, n = 0, prev = -1;
    for (J row :
        db.rows(
            "select bucket_at atTime,distribution bins from latency_distribution where cluster_id=?"
                + " and bucket_at>=? and bucket_at<? order by bucket_at",
            c,
            ts(start),
            ts(end))) {
      long t = ms(row.s("atTime")), i = (t - start) / step;
      if (i != idx) {
        counts.clear();
        idx = i;
        n = 0;
      }
      if (n == 0 && t != start + i * step || n > 0 && t != prev + WIDTH) continue;
      merge(counts, row.obj("bins"));
      n += WIDTH;
      prev = t;
      if (n == step && !counts.isEmpty()) {
        long val = rank(new TreeMap<>(counts));
        result.add(j("idx", i, "val", val, "lo", val, "hi", val, "duration", step));
      }
    }
    return result;
  }
}

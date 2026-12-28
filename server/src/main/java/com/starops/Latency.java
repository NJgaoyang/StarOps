package com.starops;

import static com.starops.Distributions.WIDTH;
import static com.starops.J.*;

import java.util.*;

/**
 * Per-cluster summaries. Audit samples are grouped by SQL start time, after query-id
 * reconciliation.
 */
final class Latency {
  static final List<Integer> LEVELS = List.of(50, 90, 95, 99);

  static String key(int p) {
    return "latency_p" + p + "_ms";
  }

  static long floor(long at) {
    return at / WIDTH * WIDTH;
  }

  static long rank(SortedMap<Long, Long> bins, int p) {
    valid(p > 0 && p <= 100);
    long total = bins.values().stream().reduce(0L, Math::addExact);
    valid(total > 0);
    long target = total / 100 * p + (total % 100 * p + 99) / 100;
    for (var e : bins.entrySet()) if ((target -= e.getValue()) <= 0) return e.getKey();
    throw fail(422, "耗时分布无效");
  }

  static final class Audit {
    final Set<String> ids = new HashSet<>();
    final TreeMap<Long, Long> bins = new TreeMap<>();
    boolean unknown;
    long samples;

    void add(J r, Set<String> expected) {
      String id = r.s("fe");
      if (!r.containsKey("ms") || r.n("ms") < 0 || r.n("ms") > 999999999999L) {
        unknown = true;
        return;
      }
      if (!expected.contains(id)) unknown = true;
      else ids.add(id);
      bins.merge(r.n("ms"), r.n("n"), Math::addExact);
      samples += r.n("n");
    }

    boolean verified(Set<String> expected) {
      return !unknown && !expected.isEmpty() && ids.equals(expected);
    }
  }

  static void refresh(Db db, String c, List<J> nodes) {
    long at = now(), end = floor(at);
    Set<String> ids = new TreeSet<>();
    for (J n : nodes) if (n.s("kind").equals("FE")) ids.add(n.s("id"));
    if (ids.isEmpty()) return;
    J prev = db.doc(c, "latency.audit");
    long checkpoint = prev.n("at", at - 3600000);
    // A short overlap handles concurrent file batches and table backfills. Rebuild, never add to
    // old counts.
    long start = Math.max(end - 3600000, floor(checkpoint) - 2 * WIDTH);
    var windows = new TreeSet<Long>();
    for (long t = start; t < end; t += WIDTH) windows.add(t);
    for (J r :
        db.rows(
            """
select distinct floor(unix_timestamp(started_at)/15)*15000 t from query_exec
 where cluster_id=? and last_seen>=? and started_at<? and started_at>=? and origin_label='AUDIT'
 and sql_class='BUSINESS'
""",
            c,
            ts(checkpoint - 60000),
            ts(start),
            ts(end - 14 * 86400000L))) windows.add(r.n("t"));
    long begin = -1, last = -1;
    for (long t : windows) {
      if (begin >= 0 && (t != last + WIDTH || t - begin >= 900000)) {
        rebuild(db, c, ids, begin, last + WIDTH);
        begin = -1;
      }
      if (begin < 0) begin = t;
      last = t;
    }
    if (begin >= 0) rebuild(db, c, ids, begin, last + WIDTH);
    J latest =
        db.one(
            "select bucket_at stamp,samples,covered,expected,verified from audit_latency_bucket"
                + " where cluster_id=? and bucket_at>=? and samples>0 order by bucket_at desc limit"
                + " 1",
            c,
            ts(end - 900000));
    db.save(c, "latency.audit", j("at", at, "recent", latest, "topology", hex(ids)));
  }

  // 旧日志没有 isQuery 时，沿用集群分位数的查询识别规则。
  private static final String AUDIT_QUERY =
      """
  sql_class='BUSINESS' and origin_label='AUDIT' and state_code='SUCCESS'
  and (source_flags->>'$.isQuery'='true' or (source_flags->>'$.isQuery' is null
  and lower(trim(sql_masked)) regexp '^(select|with|explain)([[:space:](]|$)'))
""";

  // 同一 FE 的两档分位数只扫描一次，先按耗时计数，再按累计条数取最近秩。
  static List<J> readFe(Db db, String cluster, String node, long from, long to, long step) {
    return db.rows(
        """
with counts as (
  select (unix_timestamp(started_at)*1000-?) div ? idx,duration_ms ms,count(*) n
  from query_exec q
  where cluster_id=? and fe_node_id=? and started_at>=? and started_at<?
    and exists (select 1 from sr_node f where f.id=q.fe_node_id and f.cluster_id=q.cluster_id and f.node_kind='FE')
    and duration_ms between 0 and 999999999999
    and %s
  group by idx,duration_ms
), ranked as (
  select idx,ms,sum(n) over(partition by idx order by ms) seen,
         sum(n) over(partition by idx) samples
  from counts
)
select idx,max(samples) samples,
       min(case when seen*2>=samples then ms end) fe_p50_ms,
       min(case when seen*10>=samples*9 then ms end) fe_p90_ms
from ranked group by idx order by idx
"""
            .formatted(AUDIT_QUERY),
        from,
        step,
        cluster,
        node,
        ts(from),
        ts(to));
  }

  static List<J> feSeries(
      Request x, Db db, String node, String metric, long from, long to, long step) {
    String cache = "fe:" + x.c + ":" + node + ":" + from + ":" + to + ":" + step;
    var counts =
        x.latencyWindows.computeIfAbsent(cache, ignored -> readFe(db, x.c, node, from, to, step));
    return counts.stream()
        .map(
            row -> {
              long idx = row.n("idx");
              Object value = row.get(metric);
              return j(
                  "idx",
                  idx,
                  "samples",
                  row.n("samples"),
                  "duration",
                  Math.min(step, to - from - idx * step),
                  "val",
                  value,
                  "lo",
                  value,
                  "hi",
                  value);
            })
        .toList();
  }

  static void rebuild(Db db, String c, Set<String> ids, long from, long until) {
    Map<Long, Audit> rows = new TreeMap<>();
    for (J r :
        db.rows(
            """
select floor(unix_timestamp(started_at)/15)*15000 t,fe_node_id fe,duration_ms ms,count(*) n
from query_exec where cluster_id=? and started_at>=? and started_at<?
  and %s
group by t,fe_node_id,duration_ms
"""
                .formatted(AUDIT_QUERY),
            c,
            ts(from),
            ts(until))) {
      rows.computeIfAbsent(r.n("t"), t -> new Audit()).add(r, ids);
    }
    db.atomic(
        () -> {
          db.run(
              "delete from audit_latency_bucket where cluster_id=? and bucket_at>=? and"
                  + " bucket_at<?",
              c,
              ts(from),
              ts(until));
          for (var entry : rows.entrySet()) {
            Audit a = entry.getValue();
            if (a.samples == 0) continue;
            db.run(
                "insert into audit_latency_bucket values(?,?,?,?,?,?,?)",
                c,
                ts(entry.getKey()),
                json(a.bins),
                a.samples,
                a.ids.size(),
                ids.size(),
                a.verified(ids));
          }
          return null;
        });
  }

  // Never combine independent feeds within one point. A partial external window falls back to
  // audit.
  static final class Bucket {
    final TreeMap<Long, Long> bins = new TreeMap<>();
    long duration, samples, covered = Long.MAX_VALUE, expected;
    boolean verified = true;

    void add(J row) {
      Distributions.merge(bins, row.obj("bins"));
      duration += WIDTH;
      samples += row.n("samples");
      covered = Math.min(covered, row.n("covered"));
      expected = Math.max(expected, row.n("expected"));
      verified &= row.b("verified");
    }

    J result(long i, boolean exact, long step) {
      if (bins.isEmpty()) return null;
      boolean partial = !exact && (!verified || duration < step || covered != expected);
      String basis = exact ? "完整分布" : partial ? "审计样本" : "全 FE 审计";
      String detail =
          basis
              + " · "
              + samples
              + " 条"
              + (exact
                  ? ""
                  : covered == 0 ? " · FE 来源未标记" : " · " + covered + "/" + expected + " FE 有样本");
      J r =
          j(
              "idx",
              i,
              "basis",
              basis,
              "detail",
              detail,
              "duration",
              duration,
              "bad",
              partial,
              "samples",
              samples);
      for (int p : LEVELS) r.with(key(p), rank(bins, p));
      return r;
    }
  }

  static List<J> combine(List<J> exact, List<J> audit, long from, long step) {
    TreeMap<Long, Bucket[]> all = new TreeMap<>();
    for (int type = 0; type < 2; type++) {
      for (J r : type == 0 ? exact : audit) {
        long i = (ms(r.s("stamp")) - from) / step;
        all.computeIfAbsent(i, k -> new Bucket[] {new Bucket(), new Bucket()})[type].add(r);
      }
    }
    List<J> rows = new ArrayList<>();
    all.forEach(
        (i, pair) -> {
          boolean complete = pair[0].duration == step;
          J r = pair[complete ? 0 : 1].result(i, complete, step);
          if (r != null) rows.add(r);
        });
    return rows;
  }

  static List<J> read(Db db, String c, long from, long to, long step) {
    long end = floor(Math.min(to, now()));
    // Bound memory for long ranges. Split only at chart bucket boundaries.
    long stride = Math.max(1, 21600000L / step) * step;
    List<J> result = new ArrayList<>();
    for (long start = from; start < end; start += stride) {
      long stop = Math.min(start + stride, end);
      var part =
          combine(
              db.rows(
                  "select bucket_at stamp,distribution bins,samples from latency_distribution where"
                      + " cluster_id=? and bucket_at>=? and bucket_at<? order by bucket_at",
                  c,
                  ts(start),
                  ts(stop)),
              db.rows(
                  "select bucket_at stamp,bins,samples,verified,expected,covered from"
                      + " audit_latency_bucket where cluster_id=? and bucket_at>=? and bucket_at<?"
                      + " order by bucket_at",
                  c,
                  ts(start),
                  ts(stop)),
              start,
              step);
      for (J r : part) result.add(r.with("idx", r.n("idx") + (start - from) / step));
    }
    return result;
  }

  static List<J> project(List<J> rows, String metric) {
    return rows.stream()
        .map(
            r ->
                r.only("idx duration bad basis detail samples")
                    .with("val", r.get(metric), "lo", r.get(metric), "hi", r.get(metric)))
        .toList();
  }

  static List<J> maxima(List<List<J>> series) {
    Map<Long, J> rows = new TreeMap<>();
    for (var fe : series)
      for (J r : fe)
        if (r.containsKey("val")) {
          J m = rows.computeIfAbsent(r.n("idx"), i -> j("idx", i, "basis", "FE 最大值"));
          double v = Math.max(m.num("val"), r.num("val"));
          m.with(
              "val",
              v,
              "lo",
              v,
              "hi",
              v,
              "duration",
              Math.max(m.n("duration"), r.n("duration")),
              "n",
              m.n("n") + 1);
        }
    for (J r : rows.values())
      r.with("bad", true, "detail", "FE 最大值 · " + r.n("n") + "/" + series.size() + " FE 上报");
    return new ArrayList<>(rows.values());
  }
}

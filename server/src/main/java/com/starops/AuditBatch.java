package com.starops;

import static com.starops.J.*;

import java.util.*;
import java.util.stream.Collectors;

/**
 * Bulk insert new file events in the same transaction as the file checkpoint. Queries already seen
 * through another source go through the normal reconciliation path.
 */
final class AuditBatch {
  private final Db db;
  private final String c;
  private final Queries queries;

  AuditBatch(Queries queries, String c) {
    this.queries = queries;
    db = queries.db;
    this.c = c;
  }

  private void write(String prefix, String tuple, String suffix, List<Object> args, int size) {
    if (size > 0)
      db.run(prefix + String.join(",", Collections.nCopies(size, tuple)) + suffix, args.toArray());
  }

  private Map<String, String> ids(Collection<String> queryIds) {
    List<Object> args = new ArrayList<>();
    args.add(c);
    args.addAll(queryIds);
    return db
        .rows(
            "select query_id q,id from query_exec where cluster_id=? and query_id in ("
                + String.join(",", Collections.nCopies(queryIds.size(), "?"))
                + ")",
            args.toArray())
        .stream()
        .collect(Collectors.toMap(r -> r.s("q"), r -> r.s("id"), (a, b) -> a));
  }

  void save(List<J> rows) {
    SqlSource.correlate(rows);
    for (int start = 0; start < rows.size(); start += 250)
      chunk(rows.subList(start, Math.min(rows.size(), start + 250)));
  }

  private void chunk(List<J> rows) {
    Map<String, J> fresh = new LinkedHashMap<>();
    List<J> reconcile = new ArrayList<>();
    for (J q : rows) if (fresh.putIfAbsent(q.s("queryId"), q) != null) reconcile.add(q);
    for (String seen : ids(fresh.keySet()).keySet()) reconcile.add(fresh.remove(seen));
    if (!fresh.isEmpty()) insert(fresh);
    for (J q : reconcile) queries.event(c, q);
  }

  private void insert(Map<String, J> fresh) {
    Map<String, String> templates = new TreeMap<>();
    for (J q : fresh.values()) {
      String sql = Queries.mask(q.s("sql"));
      q.with("masked", sql);
      if (sql != null && !sql.equals("[已脱敏]")) {
        String digest = hex(sql);
        templates.put(digest, sql);
        q.with("localDigest", digest);
      }
    }
    List<Object> args = new ArrayList<>();
    templates.forEach((digest, sql) -> Collections.addAll(args, c, hash(digest), sql));
    write(
        "insert into sql_template values ",
        "(null,?,?,'MASKED',1,?,now(3),now(3))",
        " on duplicate key update last_seen=now(3)",
        args,
        templates.size());
    args.clear();
    for (J q : fresh.values()) {
      String digest = q.s("localDigest");
      J flags =
          j(
              "isQuery",
              q.containsKey("isQuery") ? q.b("isQuery") : null,
              "auditFingerprint",
              Queries.fingerprint(q, q.s("masked", null)),
              "digest",
              q.get("localDigest"));
      Collections.addAll(
          args,
          c,
          hash(c + ":" + q.s("queryId")),
          q.s("queryId"),
          q.s("feNodeId"),
          c,
          digest.isEmpty() ? null : hash(digest),
          q.get("account"),
          q.get("database"),
          q.s("state"),
          ts(ms(q.s("startedAt"))),
          q.containsKey("finishedAt") ? ts(ms(q.s("finishedAt"))) : null,
          q.get("durationMs"),
          q.get("queueMs"),
          q.get("scanBytes"),
          q.get("scanRows"),
          q.get("returnRows"),
          q.get("cpuNs"),
          q.get("peakMemBytes"),
          q.get("masked"),
          json(flags),
          SqlSource.classify(q));
    }
    write(
        "insert into"
            + " query_exec(cluster_id,exec_key,query_id,fe_node_id,template_id,account_name,db_name,scope_verified,origin_label,state_code,started_at,finished_at,duration_ms,queue_ms,scan_bytes,scan_rows,return_rows,cpu_ns,peak_mem_bytes,sql_masked,source_flags,time_basis,last_seen,sql_class)"
            + " values ",
        "(?,?,?,?,(select id from sql_template where cluster_id=? and digest_hash=? and"
            + " digest_source='MASKED' and"
            + " normalizer_ver=1),?,?,0,'AUDIT',?,?,?,?,?,?,?,?,?,?,?,?,'{\"source\":\"AUDIT\",\"precision\":\"MILLISECOND\",\"estimatedStart\":false,\"estimatedEnd\":true}',now(3),?)",
        "",
        args,
        fresh.size());
    Map<String, String> ids = ids(fresh.keySet());
    args.clear();
    List<Object> links = new ArrayList<>();
    fresh.forEach(
        (key, q) -> {
          String id = Objects.requireNonNull(ids.get(key));
          Collections.addAll(
              args,
              c,
              Queries.eventKey(q),
              id,
              json(q.only("queryId origin state startedAt finishedAt")));
          Collections.addAll(links, c, id, q.s("feNodeId"));
          queries.archive.save(c, id, q.s("sql"), ms(q.s("startedAt")));
        });
    write(
        "insert into query_event values ", "(null,?,?,?,'AUDIT',now(3),?)", "", args, fresh.size());
    write(
        "insert into query_node_link values ",
        "(?,?,?,'COORDINATOR','AUDIT',now(3))",
        "",
        links,
        fresh.size());
  }
}

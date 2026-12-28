package com.starops;

import static com.starops.J.*;
import static com.starops.StarRocks3322Adapter.*;

import java.sql.Connection;
import java.time.*;
import java.util.*;
import java.util.regex.*;
import java.util.stream.*;
import org.springframework.stereotype.Component;

@Component
class Queries {
  final Db db;
  final SqlArchive archive;
  final Settings cfg;
  @org.springframework.beans.factory.annotation.Autowired WorkloadControl engine;

  Queries(Db d, Settings cfg) {
    db = d;
    archive = new SqlArchive(d, cfg);
    this.cfg = cfg;
  }

  static String mask(String sql) {
    if (sql.isBlank()) return null;
    if (sql.length() > 32768) return "[已脱敏]";
    String s =
        sql.replaceAll("(?s)/\\*.*?\\*/|(?m)--[^\\n]*|#[^\\n]*", " ")
            .replaceAll("'(?:''|\\\\.|[^'\\\\])*+'|\"(?:\"\"|\\\\.|[^\"\\\\])*+\"", "?")
            .replaceAll("\\b\\d+(?:\\.\\d+)?\\b", "?")
            .replaceAll("\\s+", " ")
            .strip();
    if (s.matches("(?i).*(password|token|secret|https?:|private.?key|access.?key|['\"\\\\]).*")
        || !s.matches(
            "(?i)^(select|with|show|explain|desc|describe|use|insert|update|delete|truncate|alter"
                + " table|drop table|create table|create materialized view)\\b.*"))
      return s.matches(
              "(?i)^(set|grant|revoke|create|alter|drop|load|admin|rollback|commit|begin)\\b.*")
          ? s.split(" ", 2)[0].toUpperCase(Locale.ROOT) + " [已脱敏]"
          : "[已脱敏]";
    return s.substring(0, Math.min(4096, s.length()));
  }

  static String searchSql(String sql) {
    return sql.toLowerCase(Locale.ROOT)
        .replaceAll("\\s+", " ")
        .strip()
        .replaceFirst(";+$", "")
        .strip()
        .replaceAll("\\s*([(),=])\\s*", "$1");
  }

  static String searchTerm(String raw) {
    // A function fragment such as count(1) needs the same literal masking as a full SELECT.
    if (raw.stripLeading().matches("(?is)[a-z_]\\w*\\s*\\(.*")) {
      String expression = mask("select " + raw);
      if (expression.startsWith("select ")) return searchSql(expression.substring(7));
    }
    String masked = mask(raw);
    return masked == null || masked.contains("[已脱敏]") ? searchSql(raw) : searchSql(masked);
  }

  static Long positive(J j, String key) {
    return j.n(key, -1) < 0 ? null : j.n(key);
  }

  static boolean terminal(String state) {
    return in(state, "SUCCESS", "FAILED", "TIMEOUT", "CANCELLED");
  }

  // Keep the original audit identity across the display/storage timezone migration.
  static J eventIdentity(J q, String fields) {
    J key = q.only(fields);
    for (String name : List.of("startedAt", "generation")) {
      if (key.s(name).endsWith("+08:00")) key.with(name, Instant.parse(key.s(name)).toString());
    }
    return key;
  }

  static String fingerprint(J q, String sql) {
    return hex(
        eventIdentity(
                q,
                "queryId isQuery state startedAt durationMs account database digest scanRows"
                    + " scanBytes returnRows refs")
            .with("masked", sql));
  }

  static byte[] eventKey(J q) {
    return hash(
        json(
            eventIdentity(
                q, "queryId origin feNodeId generation eventTime state startedAt durationMs")));
  }

  void event(String c, J q) {
    String queryId = q.s("queryId");
    if (queryId.isBlank()
        || queryId.equalsIgnoreCase("NaN")
        || queryId.length() > 128
        || q.s("startedAt").isEmpty()) return;
    String source = q.s("origin"), sql = mask(q.s("sql"));
    String digest = q.s("digest", sql == null || sql.equals("[已脱敏]") ? "" : hex(sql));
    byte[] key = hash(c + ":" + queryId);
    J old =
        db.one(
            "select id,state_code state,source_flags flags,started_at start,fe_node_id fe from"
                + " query_exec where cluster_id=? and exec_key=? for update",
            c,
            key);
    if (old != null && Math.abs(ms(old.s("start")) - ms(q.s("startedAt"))) > 2000) return;
    boolean advance =
        old == null
            || !terminal(old.s("state"))
            || source.equals("AUDIT") && terminal(q.s("state"));
    String id = old == null ? null : old.s("id");
    String auditFingerprint = source.equals("AUDIT") ? fingerprint(q, sql) : null;
    if (old != null
        && auditFingerprint != null
        && auditFingerprint.equals(old.obj("flags").s("auditFingerprint"))
        && (!q.containsKey("feNodeId") || q.s("feNodeId").equals(old.s("fe")))) return;
    if (advance) {
      String template = null;
      if (!digest.isEmpty()) {
        db.run(
            "insert into sql_template values(null,?,?,?,1,?,now(3),now(3)) on duplicate key update"
                + " last_seen=now(3),id=last_insert_id(id)",
            c,
            hash(digest),
            q.containsKey("digest") ? "ENGINE" : "MASKED",
            sql);
        template = db.id();
      }
      J flags = old == null ? j() : old.obj("flags");
      if (q.containsKey("isQuery")) flags.with("isQuery", q.b("isQuery"));
      if (auditFingerprint != null) flags.with("auditFingerprint", auditFingerprint);
      if (q.containsKey("refs")) flags.with("referencedDbs", q.get("refs"));
      else if (source.equals("AUDIT")) flags.remove("referencedDbs");
      if (!digest.isBlank()) flags.with("digest", digest);
      if (source.equals("PROC"))
        flags.with(
            "live",
            q.only(
                "connectionId resourceGroup memoryBytes spillBytes liveCpuMs observedRows"
                    + " elapsedMs"));
      J basis =
          j(
              "source",
              source,
              "precision",
              in(source, "PROC", "PROFILE") ? "SECOND" : "MILLISECOND",
              "estimatedStart",
              false,
              "estimatedEnd",
              in(source, "AUDIT", "PROFILE"));
      db.run(
          """
insert into query_exec(cluster_id,exec_key,query_id,fe_node_id,template_id,account_name,db_name,scope_verified,origin_label,state_code,started_at,finished_at,duration_ms,queue_ms,scan_bytes,scan_rows,return_rows,cpu_ns,peak_mem_bytes,sql_masked,source_flags,time_basis,last_seen,sql_class)
values(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,now(3),?)
on duplicate key update sql_class=if(values(sql_class)='BUSINESS',sql_class,values(sql_class)),id=last_insert_id(id),fe_node_id=coalesce(values(fe_node_id),fe_node_id),template_id=coalesce(values(template_id),template_id),
account_name=coalesce(values(account_name),account_name),db_name=coalesce(values(db_name),db_name),scope_verified=values(scope_verified),origin_label=values(origin_label),state_code=values(state_code),
started_at=values(started_at),finished_at=values(finished_at),duration_ms=values(duration_ms),queue_ms=coalesce(values(queue_ms),queue_ms),scan_bytes=coalesce(values(scan_bytes),scan_bytes),scan_rows=coalesce(values(scan_rows),scan_rows),return_rows=coalesce(values(return_rows),return_rows),cpu_ns=coalesce(values(cpu_ns),cpu_ns),peak_mem_bytes=coalesce(values(peak_mem_bytes),peak_mem_bytes),sql_masked=coalesce(values(sql_masked),sql_masked),source_flags=values(source_flags),time_basis=values(time_basis),last_seen=now(3),row_version=row_version+1
""",
          c,
          key,
          queryId,
          q.get("feNodeId"),
          template,
          q.get("account"),
          q.get("database"),
          flags.containsKey("referencedDbs"),
          source,
          q.s("state"),
          ts(ms(q.s("startedAt"))),
          q.containsKey("finishedAt") ? ts(ms(q.s("finishedAt"))) : null,
          positive(q, "durationMs"),
          positive(q, "queueMs"),
          positive(q, "scanBytes"),
          positive(q, "scanRows"),
          positive(q, "returnRows"),
          positive(q, "cpuNs"),
          positive(q, "peakMemBytes"),
          sql,
          json(flags),
          json(basis),
          SqlSource.classify(q));
      id = db.id();
      if (source.equals("AUDIT")) archive.save(c, id, q.s("sql"), ms(q.s("startedAt")));
    }
    db.run(
        "insert ignore into query_event values(null,?,?,?,?,now(3),?)",
        c,
        eventKey(q),
        id,
        source,
        json(q.only("queryId origin state startedAt finishedAt")));
    if (q.containsKey("feNodeId"))
      db.run(
          "replace into query_node_link values(?,?,?,'COORDINATOR',?,now(3))",
          c,
          id,
          q.s("feNodeId"),
          source);
  }

  static Long counter(String value, long factor) {
    var m =
        Pattern.compile("^([0-9]+(?:[.][0-9]+)?)(?:\\s*(?:rows|s))?$", Pattern.CASE_INSENSITIVE)
            .matcher(value.strip());
    return m.matches() ? Math.round(Double.parseDouble(m.group(1)) * factor) : null;
  }

  void live(String c, String nid, Connection conn, ZoneId zone) throws Exception {
    var mode = query(conn, "SHOW VARIABLES LIKE 'forward_to_leader'");
    valid(!mode.isEmpty() && in(mode.getFirst().s("value").toLowerCase(), "false", "0", "off"));
    var rows = query(conn, "SHOW PROC '/current_queries'");
    db.atomic(
        () -> {
          for (J r : rows) {

            event(
                c,
                j(
                    "origin",
                    "PROC",
                    "queryId",
                    r.s("queryid"),
                    "state",
                    "RUNNING",
                    "startedAt",
                    instant(r.s("starttime"), zone),
                    "account",
                    r.get("user"),
                    "database",
                    r.get("database"),
                    "feNodeId",
                    nid,
                    "connectionId",
                    r.get("connectionid"),
                    "resourceGroup",
                    r.get("resourcegroup"),
                    "observedRows",
                    counter(r.s("scanrows"), 1),
                    "memoryBytes",
                    bytes(r.s("memoryusage")),
                    "spillBytes",
                    bytes(r.s("diskspillsize")),
                    "liveCpuMs",
                    counter(r.s("cputime"), 1000),
                    "elapsedMs",
                    counter(r.s("exectime"), 1000),
                    "scanBytes",
                    bytes(r.s("scanbytes"))));
          }
          db.run(
              "update query_exec set state_code='LOST_PENDING' where cluster_id=? and fe_node_id=?"
                  + " and state_code='RUNNING' and last_seen<now(3)-interval 11 second",
              c,
              nid);
          return null;
        });
  }

  void detail(String c, String nid, String gen, StarRocks3322Adapter sr, String addr, Properties p)
      throws Exception {
    valid(!gen.isEmpty());
    String k = "detail_" + nid;
    J old = db.doc(c, k);
    boolean reset = !gen.equals(old.s("gen")) || now() - old.n("at") >= 30000;
    long start = reset ? 0 : cursor(old.n("max"));
    List<J> events =
        parse("{\"rows\":" + sr.fetch(addr, "/api/query_detail?event_time=" + start, p) + "}")
            .list("rows");
    if (events.isEmpty()) throw fail(422, "NO_QUERY_DETAIL");
    db.atomic(
        () -> {
          long max = reset ? 0 : old.n("max");
          for (J e : events) {
            long t = e.n("eventTime");
            valid(
                t > start
                    && (e.get("eventTime") instanceof Long || e.get("eventTime") instanceof Integer)
                    && !e.s("queryId").isBlank());
            max = Math.max(t, max);
            if (e.n("startTime", -1) < 0) continue;
            String state =
                switch (e.s("state")) {
                  case "FINISHED" -> "SUCCESS";
                  case "FAILED", "RUNNING", "CANCELLED" -> e.s("state");
                  default -> "UNKNOWN";
                };
            event(
                c,
                j(
                    "queryId",
                    e.s("queryId"),
                    "origin",
                    "DETAIL",
                    "feNodeId",
                    nid,
                    "generation",
                    gen,
                    "eventTime",
                    e.s("eventTime"),
                    "account",
                    e.get("user"),
                    "database",
                    e.get("database"),
                    "sql",
                    e.get("sql"),
                    "state",
                    state,
                    "startedAt",
                    iso(e.n("startTime")),
                    "finishedAt",
                    terminal(state) && e.n("endTime", -1) >= 0 ? iso(e.n("endTime")) : null,
                    "durationMs",
                    terminal(state) ? positive(e, "latency") : null,
                    "queueMs",
                    e.n("pendingTime") > 0 ? e.n("pendingTime") : null,
                    "scanBytes",
                    positive(e, "scanBytes")));
          }
          if (reset && !old.isEmpty())
            db.run(
                "insert into collector_gap"
                    + " values(null,?,'query_detail',?,?,now(3),'RESTART_OR_GAP','OPEN',null)",
                c,
                nid,
                ts(old.n("at")));
          db.save(c, k, j("at", now(), "gen", gen, "max", "" + max));
          return null;
        });
  }

  void attempts(String c, Connection conn, Properties props, ZoneId zone) throws Exception {
    long end = now();
    String[] names = props.getProperty("attemptTable").split("[.]");
    valid(names.length == 2);
    var rows =
        query(
            conn,
            "select attempt_id,sent_at from "
                + ident(names[0])
                + "."
                + ident(names[1])
                + " where sent_at >= '"
                + dateLiteral(end - 300000, zone)
                + "' and sent_at < '"
                + dateLiteral(end, zone)
                + "' order by sent_at desc,attempt_id limit"
                + " 5000");
    db.atomic(
        () -> {
          for (J r : rows) {
            String at = instant(r.s("sent_at"), zone);
            if (at != null && !r.s("attempt_id").isBlank())
              db.run(
                  "insert ignore into io_event"
                      + " values(null,?,?,'CLIENT','ATTEMPT',?,null,null,'SENT',now(3))",
                  c,
                  hash("attempt:" + r.s("attempt_id")),
                  ts(ms(at)));
          }
          return null;
        });
  }

  void audit(String c, Connection conn, Properties props, ZoneId zone) throws Exception {
    String[] names = props.getProperty("auditTable").split("\\.");
    valid(names.length == 2);
    long end = now();
    int hours = Integer.parseInt(props.getProperty("auditBackfillHours", "24"));
    valid(hours >= 1 && hours <= 336);
    String table = ident(names[0]) + "." + ident(names[1]);
    boolean refs = Boolean.parseBoolean(props.getProperty("verifiedReferences"));
    String projection = props.getProperty("auditProjection", "");
    if (!projection.isEmpty())
      table = "(select " + projection + " from " + table + ") starops_audit";
    String source = hex(List.of(table, zone.getId()));
    if (!source.equals(db.doc(c, "auditSource").s("id"))) {
      db.atomic(
          () -> {
            db.save(c, "auditSource", j("id", source));
            db.save(c, "auditCursor", j());
            db.save(c, "auditBackfill", j());
            return null;
          });
    }
    String extra =
        (projection.contains(" AS StarOpsFE") ? ",StarOpsFE" : "")
            + (projection.contains(" AS StarOpsQuery") ? ",StarOpsQuery" : "");
    Map<String, String> feIds = new HashMap<>();
    if (extra.contains("StarOpsFE")) {
      for (J node :
          db.rows(
              "select id,host_name host,engine_id engine from sr_node where cluster_id=? and"
                  + " node_kind='FE' and retired_at is null",
              c)) {
        String engine = node.s("engine");
        for (String alias :
            List.of(node.s("host"), engine, engine.substring(engine.indexOf(':') + 1))) {
          if (!alias.isBlank()) feIds.merge(alias, node.s("id"), (a, b) -> a.equals(b) ? a : "");
        }
      }
      feIds.values().removeIf(String::isBlank);
    }
    scanAudit(c, conn, table, zone, "auditCursor", end - 3600000, end, refs, extra, feIds);
    J old = db.doc(c, "auditBackfill");
    long upper = old.n("upper", end - 300000);
    if (upper <= end - hours * 3600000L) upper = end - 300000;
    scanAudit(
        c,
        conn,
        table,
        zone,
        "auditBackfill",
        Math.max(end - hours * 3600000L, upper - 900000),
        upper,
        refs,
        extra,
        feIds);
  }

  static String dateLiteral(long t, ZoneId zone) {
    return Instant.ofEpochMilli(t)
        .atZone(zone)
        .format(
            java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT));
  }

  void scanAudit(
      String c,
      Connection conn,
      String table,
      ZoneId zone,
      String key,
      long lower,
      long upper,
      boolean refs,
      String extra,
      Map<String, String> feIds)
      throws Exception {
    J old = db.doc(c, key);
    boolean next = old.containsKey("last");
    boolean backfill = key.equals("auditBackfill");
    long start = next ? old.n("last") : backfill ? lower : old.n("at", lower) - 300000;
    long until = next ? old.n("end") : upper;
    String from = dateLiteral(start, zone), end = dateLiteral(until, zone);
    String seek = "";
    if (next) {
      valid(old.s("qid").matches("[A-Za-z0-9_:-]{1,128}"));
      seek = " and (Timestamp > '" + from + "' or QueryId > '" + old.s("qid") + "')";
    }
    var rows =
        query(
            conn,
            "select QueryId,Timestamp,Time,User,Db,State,ScanBytes,ScanRows,ReturnRows,Stmt,Digest"
                + extra
                + (refs ? ",ReferencedDbs" : "")
                + " from "
                + table
                + " where QueryId is not null and QueryId<>'' and Timestamp >= '"
                + from
                + "' and Timestamp < '"
                + end
                + "'"
                + seek
                + " order by Timestamp,QueryId limit 1000");
    db.atomic(
        () -> {
          long max = start;
          for (J r : rows) {
            String at = instant(r.s("timestamp"), zone);
            valid(at != null);
            max = Math.max(max, ms(at));
            if (refs && r.containsKey("referenceddbs")) {
              List<String> values = parse("{\"v\":" + r.s("referenceddbs") + "}").strings("v");
              valid(values.stream().allMatch(v -> !v.isBlank() && v.length() <= 192));
              r.with("refs", values);
            }
            Long duration = positive(r, "time");
            String state =
                switch (r.s("state")) {
                  case "EOF", "OK", "FINISHED", "SUCCESS" -> "SUCCESS";
                  case "ERR", "FAILED" -> "FAILED";
                  case "CANCELLED", "TIMEOUT" -> r.s("state");
                  default -> "UNKNOWN";
                };
            event(
                c,
                j(
                    "origin",
                    "AUDIT",
                    "queryId",
                    r.s("queryid"),
                    "feNodeId",
                    feIds.get(r.s("staropsfe")),
                    "isQuery",
                    r.get("staropsquery"),
                    "refs",
                    r.get("refs"),
                    "startedAt",
                    at,
                    "durationMs",
                    duration,
                    "finishedAt",
                    duration != null ? iso(ms(at) + duration) : null,
                    "state",
                    state,
                    "account",
                    r.get("user"),
                    "database",
                    r.get("db"),
                    "sql",
                    r.get("stmt"),
                    "digest",
                    r.get("digest"),
                    "scanBytes",
                    positive(r, "scanbytes"),
                    "scanRows",
                    positive(r, "scanrows"),
                    "returnRows",
                    positive(r, "returnrows")));
          }
          J cp = j("at", until, "upper", backfill ? (next ? old.n("lower") : lower) : null);
          if (rows.size() == 1000)
            cp.with(
                "last",
                max,
                "end",
                until,
                "lower",
                next ? old.n("lower") : lower,
                "qid",
                rows.getLast().s("queryid"));
          db.save(c, key, cp);
          return null;
        });
  }

  static Long duration(String s) {
    Matcher m = Pattern.compile("([0-9.]+)(ns|us|ms|s|m|h)").matcher(s);
    int pos = 0;
    double total = 0;
    while (m.find()) {
      if (m.start() != pos) return null;
      pos = m.end();
      total +=
          Double.parseDouble(m.group(1))
              * switch (m.group(2)) {
                case "ns" -> 1e-6;
                case "us" -> 1e-3;
                case "ms" -> 1;
                case "s" -> 1000;
                case "m" -> 60000;
                default -> 3600000;
              };
    }
    return pos > 0 && pos == s.length() ? Math.round(total) : null;
  }

  static J parsePlan(String text) {
    J result =
        j(
            "schemaVersion",
            1,
            "kind",
            "MISSING",
            "nodes",
            List.of(),
            "edges",
            List.of(),
            "partial",
            true,
            "missing",
            List.of("Profile"),
            "reason",
            "协调 FE 未捕获、已淘汰或不支持短路点查");
    if (text == null || text.isBlank()) return result;
    List<String> lines = new ArrayList<>();
    List<J> nodes = new ArrayList<>(), edges = new ArrayList<>();
    Deque<J> stack = new ArrayDeque<>();
    text = text.replaceAll("\\x1B\\[[0-9;]*m", "");
    Pattern pat =
        Pattern.compile("^(\\s*)([A-Z_]+)(?:\\s*\\(id=(\\d+)\\).*|(?<=RESULT_SINK)\\s*)$");
    String fragment = null;
    for (String line : text.split("\\R")) {
      if (line.matches("(?i).*\\b(sql|stmt|token|password|query statement|secret|predicate)\\b.*"))
        continue;
      String t = line.replace('│', ' ').replace('└', ' ').replace('├', ' ').replace('─', ' ');
      Matcher m = pat.matcher(t);
      if (m.matches() && nodes.size() < 500) {
        int depth = m.group(1).length();
        J n =
            j("id", "op" + nodes.size(), "type", m.group(2), "depth", depth, "fragment", fragment);
        while (!stack.isEmpty() && stack.peek().n("depth") >= depth) stack.pop();
        if (!stack.isEmpty()
            && line.matches(".*[└├].*")
            && !stack.peek().s("type").contains("EXCHANGE"))
          edges.add(j("from", n.s("id"), "to", stack.peek().s("id"), "kind", "CHILD"));
        stack.push(n);
        nodes.add(n);
        lines.add(
            " ".repeat(Math.min(depth, 200))
                + m.group(2)
                + (m.group(3) == null ? "" : " (id=" + m.group(3) + ")"));
      } else if (!stack.isEmpty() && t.strip().matches("OutputRows: [0-9]+")) {
        stack.peek().with("actualRows", t.strip().substring(12));
        lines.add(t);
      } else if (!stack.isEmpty() && t.strip().matches("TotalTime: [0-9.usmhn]+ .*")) {
        String v = t.strip().split(" ")[1];
        lines.add("TotalTime: " + v);
      } else if (line.strip().matches("Fragment \\d+")) {
        fragment = line.strip();
        stack.clear();
        lines.add(line.replaceAll("[^A-Za-z0-9 ]", ""));
      } else if (t.matches("\\s*[- ]*[A-Za-z0-9_ ]+:\\s*[0-9.]+(?:[ KMGnsB%]+)?\\s*")
          && lines.size() < 3000) lines.add(t);
    }
    return result.with(
        "kind",
        nodes.isEmpty() ? "TEXT" : "PROFILE",
        "maskedText",
        String.join("\n", lines),
        "nodes",
        nodes,
        "edges",
        edges,
        "capturedAt",
        time(),
        "missing",
        List.of("未验证的边与属性已省略"),
        "reason",
        nodes.isEmpty() ? "格式未识别，仅展示安全文本" : null);
  }

  static J parsePlan(String text, String build) {
    J plan = parsePlan(text);
    if (text != null && !text.isBlank() && !build.matches("3[.]3[.]22(?:[-+].*)?"))
      plan.with(
          "nodes",
          List.of(),
          "edges",
          List.of(),
          "kind",
          "TEXT",
          "partial",
          true,
          "reason",
          "当前构建未验证，仅展示脱敏文本");
    return plan;
  }

  void profiles(String c, String nid, Connection conn, ZoneId zone) throws Exception {
    String build =
        db.need("select engine_version v from sr_node where cluster_id=? and id=?", c, nid).s("v");
    int quota = 5;
    for (J r : query(conn, "SHOW PROFILELIST LIMIT 100")) {
      String qid = r.s("queryid", r.s("query id"));
      if (!qid.matches("[a-fA-F0-9]{8}(?:-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}")) continue;
      String started = instant(r.s("starttime"), zone);
      Long dur = duration(r.s("time"));
      J existing =
          db.one(
              "select state_code state,origin_label origin from query_exec where cluster_id=? and"
                  + " query_id=?",
              c,
              qid);
      if (started != null
          && dur != null
          && r.s("state").equalsIgnoreCase("Finished")
          && (existing == null || in(existing.s("state"), "RUNNING", "LOST_PENDING"))) {
        db.atomic(
            () -> {
              event(
                  c,
                  j(
                      "origin",
                      "PROFILE",
                      "queryId",
                      qid,
                      "feNodeId",
                      nid,
                      "sql",
                      r.get("statement"),
                      "state",
                      "SUCCESS",
                      "startedAt",
                      started,
                      "durationMs",
                      dur,
                      "finishedAt",
                      iso(ms(started) + dur)));
              return null;
            });
      }
      J q =
          db.one(
              "select id from query_exec where cluster_id=? and query_id=? and fe_node_id=? and not"
                  + " exists(select 1 from profile_snapshot where execution_id=query_exec.id and"
                  + " parser_ver='3322-v2')",
              c,
              qid,
              nid);
      if (q == null) continue;
      List<J> result = query(conn, "select get_query_profile('" + qid + "') as prof");
      String text = result.isEmpty() ? "" : result.getFirst().s("prof");
      if (!text.isBlank() && text.length() < 8388608) {
        try {
          String analyzed =
              query(conn, "ANALYZE PROFILE FROM '" + qid + "'").stream()
                  .flatMap(t -> t.values().stream())
                  .map(Object::toString)
                  .collect(Collectors.joining("\n"));
          if (!analyzed.isBlank()) text = analyzed;
        } catch (Exception ignored) {
        }
        savePlan(c, q.s("id"), parsePlan(text, build));
      }
      if (--quota == 0) break;
    }
  }

  void savePlan(String c, String id, J plan) {
    db.run(
        "insert ignore into profile_snapshot"
            + " values(null,?,?,?,'PROFILE',?,now(3),'3322-v2',?,null,null,?,now(3)+interval ? "
            + " day)",
        c,
        id,
        hash(json(plan)),
        plan.s("kind"),
        json(plan),
        json(plan).length(),
        policy(c).n("profileDays", 7));
  }

  J policy(String c) {
    return db.need("select policy_json policy from sr_cluster where id=?", c)
        .obj("policy")
        .obj("retention");
  }

  void workloads(String c, String kind, List<J> rows, ZoneId zone, boolean calibrated) {
    db.atomic(
        () -> {
          J options = policy(c);
          long oldest =
              options.containsKey("autoClean") && !options.b("autoClean")
                  ? Long.MIN_VALUE
                  : now() - options.n("loadDays", 7) * 86400000L;
          for (J r : rows) {
            boolean mv = kind.equals("mv"), stream = kind.equals("stream");
            String database = r.s(mv ? "table_schema" : stream ? "db_name" : "database_name"),
                name = r.s("table_name", "未提供");
            String start =
                instant(
                    r.s(mv ? "last_refresh_start_time" : stream ? "create_time_ms" : "create_time"),
                    zone);
            String state = r.s(mv ? "last_refresh_state" : "state", "UNKNOWN");
            J info =
                mv
                    ? j(
                        "name",
                        name,
                        "baseTables",
                        List.of(),
                        "schedule",
                        r.get("refresh_type"),
                        "lastRunAt",
                        start,
                        "definitionMasked",
                        mask(r.s("materialized_view_definition")),
                        "canRefresh",
                        false)
                    : j(
                        "label",
                        r.s("label"),
                        "type",
                        r.s("type"),
                        "table",
                        name,
                        "loadedRows",
                        positive(r, stream ? "num_rows_normal" : "sink_rows"),
                        "canRetry",
                        false);
            if (mv) {
              info.put("jobId", r.s("materialized_view_id"));
              if (r.s("last_refresh_duration").matches("[0-9.]+"))
                info.with("durationMs", Math.round(r.num("last_refresh_duration") * 1000));
              Matcher tables =
                  Pattern.compile(
                          "(?i)(?:FROM|JOIN) +[`]([A-Za-z0-9_-]+)[`][.][`]([A-Za-z0-9_-]+)[`]")
                      .matcher(r.s("materialized_view_definition").replaceAll("[\\r\\n]+", " "));
              Set<String> bases = new LinkedHashSet<>();
              while (tables.find()) bases.add(tables.group(1) + "." + tables.group(2));
              info.with("baseTables", bases);
            }
            String finish = null;
            if (!mv) {
              info.put("jobId", r.s(stream ? "id" : "job_id"));
              Matcher pct = Pattern.compile("(?:LOAD:)?([0-9.]+)%$").matcher(r.s("progress"));
              if (pct.find()) info.with("progressPct", Double.parseDouble(pct.group(1)));
              finish = instant(r.s(stream ? "end_time_ms" : "load_finish_time"), zone);
              if (finish != null
                  && in(state, "SUCCESS", "FINISHED", "CANCELLED", "FAILED")
                  && ms(finish) < oldest) continue;
              if (in(state, "SUCCESS", "FINISHED")) info.with("lastSuccessAt", finish);
              if (start != null && finish != null && ms(finish) >= ms(start))
                info.with("durationMs", ms(finish) - ms(start));
            }
            if (in(state, "FAILED", "CANCELLED")) info.with("advice", "请核对上游作业日志和数据源，避免重复提交");
            if (!stream
                || db.count(
                        "select count(*) from workload where cluster_id=? and kind='load' and"
                            + " external_key=?",
                        c,
                        hash("load" + database + r.s("id") + name))
                    == 0)
              db.run(
                  """
insert into workload values(null,?,?,?,?,?,?,?,?,?,?,null,?,null,now(3)) on duplicate key update finished_at=values(finished_at),loaded_rows=values(loaded_rows),state_code=values(state_code),detail_masked=values(detail_masked),last_seen=now(3)
""",
                  c,
                  kind,
                  hash(
                      kind
                          + database
                          + r.s(mv ? "materialized_view_id" : stream ? "id" : "job_id")
                          + name),
                  database,
                  name,
                  r.get("label"),
                  state,
                  start == null ? null : ts(ms(start)),
                  finish == null ? null : ts(ms(finish)),
                  info.get("loadedRows"),
                  json(info));
            if (!stream && !mv && in(r.s("type"), "STREAM_LOAD", "PARALLEL_STREAM_LOAD")) {
              db.run(
                  "delete from workload where cluster_id=? and kind='stream' and external_key=?",
                  c,
                  hash("stream" + database + r.s("job_id") + name));
            }
            J fact = stream ? stream(r, zone, calibrated) : null;
            if (fact != null)
              db.run(
                  """
insert into io_event values(null,?,?,'STREAM_LOAD','FINISH',?,?,?,'SUCCESS',now(3)) on duplicate key update outcome=if(amount_bytes<=>values(amount_bytes) and event_at=values(event_at),outcome,'CONFLICT')
""",
                  c,
                  hash(fact.s("txn")),
                  ts(ms(fact.s("at"))),
                  fact.s("txn"),
                  fact.get("amount"));
          }
          return null;
        });
  }

  static boolean allowed(J grant, J q) {
    List<String> values = grant.strings("values"), refs = q.obj("flags").strings("referencedDbs");
    return switch (grant.s("scopeMode")) {
      case "ALL" -> true;
      case "ACCOUNT" -> values.contains(q.s("account"));
      case "DB" -> !refs.isEmpty() && values.containsAll(refs);
      default -> false;
    };
  }

  // Restrict lookups and history in MySQL before applying scope and field projections.
  private List<J> visible(Request x, String condition, Object... params) {
    Object[] args = new Object[params.length + 1];
    args[0] = x.c;
    System.arraycopy(params, 0, args, 1, params.length);
    List<J> rows =
        db.rows(
            """
select q.id,%s sqlClass,query_id queryId,account_name account,db_name \u0060database\u0060,state_code state,started_at startedAt,finished_at finishedAt,duration_ms durationMs,
queue_ms queueMs,scan_bytes scanBytes,sql_masked maskedSql,time_basis basis,origin_label origin,template_id templateId,fe_node_id feNodeId,last_seen lastSeen,source_flags flags,
cpu_ns cpuNs,peak_mem_bytes peakMemBytes,scan_rows scanRows,return_rows returnRows,
(select state_code from profile_snapshot where execution_id=q.id and expires_at>now(3) order by id desc limit 1) profileState
from query_exec q where cluster_id=?
"""
                    .formatted(SqlSource.DISPLAY)
                + " and ("
                + condition
                + ") order by started_at desc,id desc",
            args);
    return rows.stream()
        .filter(q -> allowed(x.grant, q))
        .map(
            r ->
                r.with(
                        "id",
                        r.s("id"),
                        "timeBasis",
                        r.obj("basis"),
                        "stats",
                        r.only("cpuNs peakMemBytes scanRows returnRows"),
                        "textState",
                        r.containsKey("maskedSql") ? "MASKED" : "NOT_COLLECTED",
                        "digest",
                        r.obj("flags").get("digest"),
                        "profileReason",
                        !r.containsKey("profileState") && x.can("sql.plan")
                            ? "协调 FE 未捕获、已过期或执行 ID 无法关联"
                            : null,
                        "elapsedMs",
                        r.s("state").equals("RUNNING") ? r.obj("flags").get("elapsedMs") : null)
                    .merge(r.s("state").equals("RUNNING") ? r.obj("flags").obj("live") : j()))
        .toList();
  }

  static boolean slow(J q, J p) {
    return terminal(q.s("state"))
        && q.containsKey("durationMs")
        && q.n("durationMs") >= p.n("slowThresholdMs", 5000)
        && (p.s("outcome", "SUCCESS").equals("ALL")
            || p.s("outcome", "SUCCESS").equals(q.s("state")));
  }

  static Comparator<J> queryOrder(String sort, boolean live) {
    String k = live ? "elapsedMs" : "durationMs";
    Comparator<Long> direction =
        sort.endsWith("_ASC") ? Comparator.naturalOrder() : Comparator.reverseOrder();
    return Comparator.<J, Long>comparing(
            r ->
                sort.startsWith("DURATION")
                    ? (r.containsKey(k) ? Long.valueOf(r.n(k)) : null)
                    : Long.valueOf(ms(r.s("startedAt"))),
            Comparator.nullsLast(direction))
        .thenComparingLong(r -> r.n("id"));
  }

  List<J> filtered(Request x, boolean live) {
    J p = x.p;
    long from = x.from(), to = x.to();
    String sort = p.s("sort", "START_DESC");
    Comparator<J> order = queryOrder(sort, live);
    String term = searchTerm(p.s("q"));
    return (live
            ? visible(
                x,
                "state_code='RUNNING' and last_seen>=now(3)-interval 11 second"
                    + SqlSource.predicate(p))
            : visible(
                x,
                "started_at>=? and started_at<? and state_code<>'RUNNING'" + SqlSource.predicate(p),
                ts(from),
                ts(to)))
        .stream()
            .filter(
                r -> {
                  if (live != r.s("state").equals("RUNNING")
                      || !live && (ms(r.s("startedAt")) < from || ms(r.s("startedAt")) >= to))
                    return false;
                  if (!x.eq(
                          r,
                          "account",
                          "state",
                          "origin",
                          "templateId",
                          "queryId",
                          "digest",
                          "feNodeId")
                      || p.containsKey("db") && !p.s("db").equals(r.s("database"))
                      || !x.matches(
                              r.only("queryId account database digest maskedSql origin feNodeId"))
                          && !searchSql(r.s("maskedSql")).contains(term)) return false;
                  if (r.n("durationMs", r.n("elapsedMs")) < p.n("minDurationMs")) return false;
                  return switch (p.s("view")) {
                    case "SLOW" -> slow(r, p);
                    case "FAILURES" -> in(r.s("state"), "FAILED", "TIMEOUT", "CANCELLED");
                    default -> true;
                  };
                })
            .sorted(order)
            .toList();
  }

  static long p95(List<J> rows) {
    return rows.stream()
        .mapToLong(q -> q.n("durationMs"))
        .sorted()
        .skip(Math.max(0, (long) Math.ceil(rows.size() * 0.95) - 1))
        .findFirst()
        .orElseThrow();
  }

  List<J> templates(List<J> rows) {
    var groups =
        rows.stream()
            .filter(r -> r.containsKey("templateId") && r.containsKey("durationMs"))
            .collect(Collectors.groupingBy(q -> q.s("templateId")));
    return groups.entrySet().stream()
        .map(
            e -> {
              var list = e.getValue();
              var stats = list.stream().mapToLong(q -> q.n("durationMs")).summaryStatistics();
              return list.getFirst()
                  .only("digest maskedSql")
                  .with(
                      "id",
                      e.getKey(),
                      "executions",
                      list.size(),
                      "meanMs",
                      stats.getAverage(),
                      "p95Ms",
                      p95(list),
                      "maxMs",
                      stats.getMax(),
                      "sumMs",
                      stats.getSum(),
                      "profileCount",
                      list.stream().filter(q -> q.containsKey("profileState")).count(),
                      "approximate",
                      !cfg.mock());
            })
        .sorted(
            Comparator.comparingLong((J t) -> t.n("executions"))
                .reversed()
                .thenComparingLong(t -> t.n("id")))
        .toList();
  }

  J get(Request x, String id) {
    return found(
        visible(x, "q.id=?", id).stream()
            .filter(q -> q.s("id").equals(id))
            .findFirst()
            .orElse(null));
  }

  J plan(String c, String id) {
    J r =
        db.one(
            "select graph_json graph from profile_snapshot where cluster_id=? and execution_id=?"
                + " and expires_at>now(3) order by id desc limit 1",
            c,
            id);
    return r == null ? parsePlan("") : r.obj("graph");
  }

  J analyze(Request x, J q) {
    J plan = plan(x.c, q.s("id"));
    List<J> findings = new ArrayList<>();
    for (J rule :
        List.of(
            j(
                "k",
                "durationMs",
                "threshold",
                5000,
                "title",
                "执行耗时较高",
                "advice",
                "核对排队时间和高耗时算子",
                "unit",
                "ms"),
            j(
                "k",
                "scanBytes",
                "threshold",
                1000000000,
                "title",
                "扫描数据量大",
                "advice",
                "检查分区裁剪和谓词下推",
                "unit",
                "B"),
            j(
                "k",
                "queueMs",
                "threshold",
                1000,
                "title",
                "排队时间较长",
                "advice",
                "检查并发和资源组",
                "unit",
                "ms"))) {
      String k = rule.s("k");
      if (q.n(k) < rule.n("threshold")) continue;
      String op =
          k.equals("scanBytes")
              ? plan.list("nodes").stream()
                  .filter(n -> n.s("type").contains("SCAN"))
                  .map(n -> n.s("id"))
                  .findFirst()
                  .orElse(null)
              : null;
      findings.add(
          j(
              "level",
              "WARNING",
              "ruleKey",
              k,
              "title",
              rule.s("title"),
              "detail",
              q.s(k) + " " + rule.s("unit"),
              "operatorKey",
              op,
              "evidence",
              List.of(j("key", k, "value", q.get(k), "unit", rule.s("unit"), "quality", "OK")),
              "advice",
              rule.s("advice")));
    }
    J result =
        j(
            "executionId",
            q.s("id"),
            "state",
            "SUCCEEDED",
            "findings",
            findings,
            "reason",
            findings.isEmpty() ? "现有证据未触发诊断规则" : null,
            "rulesVersion",
            "1");
    db.run(
        "insert into analysis_job"
            + " values(null,?,?,?,?,'1','SUCCEEDED',?,null,null,1,1,now(3),now(3)) on duplicate key"
            + " update id=last_insert_id(id)",
        x.c,
        q.s("id"),
        x.uid(),
        hash(json(result)),
        json(result));
    return result.with("id", db.id());
  }

  String coverage(String c) {
    if (cfg.mock()) return "合成数据";
    var rows =
        db.rows(
            "select target_key target,last_error error,timestampdiff(second,last_ok,now()) lagSec"
                + " from collector_state where cluster_id=? and collector_key='audit'",
            c);
    long count =
        rows.stream().filter(v -> v.s("error").isEmpty() && v.n("lagSec", 999) < 60).count();
    if (count > 0)
      return rows.stream().anyMatch(r -> r.s("target").equals("cluster") && r.s("error").isEmpty())
          ? "审计表已接入"
          : "FE 审计日志 · "
              + count
              + " / "
              + db.count(
                  "select count(*) from sr_node where cluster_id=? and node_kind='FE' and"
                      + " retired_at is null",
                  c)
              + " 个节点采集中";
    return "暂无有效审计源，短 SQL 可能缺失";
  }

  List<J> details(Request x, List<J> keys) {
    List<J> result = new ArrayList<>();
    for (int i = 0; i < keys.size(); i += 500) {
      List<J> part = keys.subList(i, Math.min(keys.size(), i + 500));
      String placeholders = String.join(",", Collections.nCopies(part.size(), "?"));
      Map<String, J> index =
          visible(x, "q.id in (" + placeholders + ")", part.stream().map(k -> k.s("id")).toArray())
              .stream()
              .collect(Collectors.toMap(r -> r.s("id"), r -> r));
      for (J k : part) if (index.containsKey(k.s("id"))) result.add(index.get(k.s("id")));
    }
    return result;
  }

  J summary(Request x, List<J> rows) {
    String coverage = coverage(x.c);
    J p = x.p;

    var slow =
        rows.stream().filter(q -> slow(q, p)).mapToLong(q -> q.n("durationMs")).summaryStatistics();
    J summary =
        j(
            "history",
            rows.size(),
            "running",
            filtered(x, true).size(),
            "templates",
            templates(rows).size(),
            "failedOrCancelled",
            rows.stream().filter(r -> in(r.s("state"), "FAILED", "TIMEOUT", "CANCELLED")).count(),
            "slow",
            slow.getCount(),
            "asOf",
            time(),
            "partial",
            !cfg.mock(),
            "coverage",
            coverage);
    var timed =
        rows.stream().filter(r -> terminal(r.s("state")) && r.containsKey("durationMs")).toList();
    if (!timed.isEmpty()) summary.with("p95Ms", p95(timed));
    if (slow.getCount() > 0)
      summary.with(
          "slowAvgMs", slow.getAverage(), "slowMaxMs", slow.getMax(), "slowSumMs", slow.getSum());
    return summary;
  }

  Object handle(Request x, String op) {
    String c = x.c, id = x.id;
    J p = x.p;
    String coverage = coverage(x.c);
    boolean indexed = !cfg.mock() && x.grant.s("scopeMode").equals("ALL");
    if (indexed && op.equals("getQueries")) {
      List<J> rows =
          p.s("cursor").isEmpty() && p.s("snapshot").isEmpty()
              ? QueryIndex.load(this, x, coverage)
              : List.of();
      J page = x.page(rows);
      var saved = x.checked(page.s("snapshot"));
      valid(saved.rows() instanceof QueryIndex);
      return page.with(
          "items", details(x, page.list("items")), "partial", true, "warnings", List.of(coverage));
    }
    switch (op) {
      case "getQueries":
      case "getQueriesLive":
      case "getTemplates":
        {
          String view = p.s("view");
          p.remove("view");
          List<J> base = List.of();
          if (indexed && op.equals("getQueriesLive")) QueryIndex.load(this, x, coverage);
          else {
            base = filtered(x, false);
            x.cohort = summary(x, base);
          }
          if (!view.isBlank()) p.put("view", view);
          List<J> rows =
              op.endsWith("Live")
                  ? filtered(x, true)
                  : switch (view) {
                    case "SLOW" -> base.stream().filter(r -> slow(r, p)).toList();
                    case "FAILURES" ->
                        base.stream()
                            .filter(r -> in(r.s("state"), "FAILED", "TIMEOUT", "CANCELLED"))
                            .toList();
                    default -> base;
                  };
          return x.page(op.endsWith("Templates") ? templates(rows) : rows)
              .with("partial", !cfg.mock(), "warnings", List.of(coverage));
        }
      case "getQueriesOptions":
        {
          var rows =
              indexed
                  ? db.rows(
                      "select distinct account_name account,db_name `database` from query_exec"
                          + " where cluster_id=? and started_at>=? and started_at<?"
                          + SqlSource.predicate(x.p),
                      x.c,
                      ts(x.from()),
                      ts(x.to()))
                  : visible(
                      x,
                      "started_at>=? and started_at<?" + SqlSource.predicate(x.p),
                      ts(x.from()),
                      ts(x.to()));
          return j(
              "accounts",
              rows.stream().map(q -> q.s("account")).distinct().toList(),
              "databases",
              rows.stream().map(q -> q.s("database")).distinct().toList(),
              "coverage",
              coverage,
              "templatesAvailable",
              true);
        }
      case "getQueriesSummary":
        {
          if (p.containsKey("snapshot")) {
            var cached = x.checked(p.s("snapshot"));
            valid(!cached.summary().isEmpty());
            return cached.summary();
          }
          if (indexed) {
            QueryIndex.load(this, x, coverage);
            return x.cohort;
          }
          return summary(x, filtered(x, false));
        }
      case "getNodesNidQueries":
        var links =
            db.sql.queryForList(
                "select execution_id from query_node_link where cluster_id=? and node_id=?",
                String.class,
                c,
                id);
        return x.page(
            filtered(x, true).stream()
                .filter(q -> links.contains(q.s("id")))
                .map(q -> q.with("linkBasis", "已验证的协调或参与关系"))
                .toList());
      case "getQueriesQid":
        return get(x, id);
      case "postQueriesQidReveal":
        get(x, id);
        if (!cfg.mock()) return archive.reveal(c, id);
        check(cfg.mock() && db.doc(c, "texts").containsKey(id), 422, "未授权留存原文，仅提供脱敏摘要");
        return j("text", db.doc(c, "texts").s(id), "expiresAt", iso(now() + 60000));
      case "getQueriesQidPlan":
        get(x, id);
        valid(!p.containsKey("snapshotId") || p.s("snapshotId").equals(id));
        return plan(c, id);
      case "postQueriesQidAnalysis":
        return analyze(x, get(x, id));
      case "getAnalysisAid":
        J a =
            db.need(
                "select execution_id q,result_json result from analysis_job where cluster_id=? and"
                    + " id=?",
                c,
                id);
        get(x, a.s("q"));
        return a.obj("result").with("id", id);
      case "getTemplatesTidSamples":
        return x.page(
            visible(x, "template_id=? and state_code='SUCCESS'", id).stream()
                .filter(
                    r ->
                        r.s("templateId").equals(id)
                            && r.containsKey("profileState")
                            && r.s("state").equals("SUCCESS")
                            && !r.s("id").equals(p.s("exclude")))
                .map(
                    r ->
                        r.with(
                            "executionId",
                            r.s("id"),
                            "snapshotId",
                            r.s("id"),
                            "profileKind",
                            r.s("profileState")))
                .toList());
      case "getCompare":
        {
          J l = get(x, p.s("left")), r = get(x, p.s("right"));
          check(
              !l.s("id").equals(r.s("id"))
                  && l.containsKey("templateId")
                  && l.s("templateId").equals(r.s("templateId"))
                  && l.s("state").equals("SUCCESS")
                  && r.s("state").equals("SUCCESS")
                  && l.containsKey("profileState")
                  && r.containsKey("profileState"),
              422,
              "请选择同一模板下两次成功且有计划的执行");
          valid(
              (!p.containsKey("leftSnapshotId") || p.s("leftSnapshotId").equals(l.s("id")))
                  && (!p.containsKey("rightSnapshotId")
                      || p.s("rightSnapshotId").equals(r.s("id"))));
          boolean comp =
              l.containsKey("durationMs")
                  && r.containsKey("durationMs")
                  && l.obj("basis").equals(r.obj("basis"));
          J lp = plan(c, l.s("id")), rp = plan(c, r.s("id"));
          var differences = new ArrayList<J>();
          for (String key :
              List.of(
                  "durationMs",
                  "queueMs",
                  "scanBytes",
                  "peakMemBytes",
                  "scanRows",
                  "returnRows",
                  "cpuNs")) {
            if (!l.containsKey(key) && !r.containsKey(key)) continue;
            String unit =
                key.endsWith("Ms")
                    ? "ms"
                    : key.endsWith("Bytes") ? "B" : key.endsWith("Ns") ? "ns" : "行";
            differences.add(
                j(
                    "key",
                    key,
                    "left",
                    l.s(key, "—"),
                    "right",
                    r.s(key, "—"),
                    "unit",
                    unit,
                    "comparable",
                    l.containsKey(key) && r.containsKey(key) && (!key.endsWith("Ms") || comp)));
          }
          List<J> ln = lp.list("nodes"), rn = rp.list("nodes");
          for (int i = 0; i < Math.max(ln.size(), rn.size()); i++) {
            String oldType = i < ln.size() ? ln.get(i).s("type") : "—",
                b = i < rn.size() ? rn.get(i).s("type") : "—";
            if (!oldType.equals(b))
              differences.add(
                  j("key", "operator #" + i, "left", oldType, "right", b, "comparable", false));
          }
          return j(
              "left",
              l,
              "right",
              r,
              "leftPlan",
              lp,
              "rightPlan",
              rp,
              "differences",
              differences,
              "ratio",
              comp && l.n("durationMs") > 0 && r.n("durationMs") > 0
                  ? r.num("durationMs") / l.num("durationMs")
                  : null);
        }
      default:
        {
          boolean mv = op.startsWith("getMvs");
          boolean single = op.endsWith("Wid");
          List<J> rows =
              db
                  .rows(
                      "select id,db_name 'database',state_code state,detail_masked info,started_at"
                          + " start from workload where cluster_id=? and (kind='mv')=? order by id"
                          + " desc",
                      c,
                      mv)
                  .stream()
                  .filter(
                      r ->
                          mv
                              || single
                              || r.containsKey("start")
                                  && ms(r.s("start")) >= x.from()
                                  && ms(r.s("start")) < x.to())
                  .map(r -> r.obj("info").merge(r.only("id database state")))
                  .filter(
                      r -> x.eq(r, "state") && x.matches(r.only("database table name label type")))
                  .toList();
          if (cfg.execution() && !cfg.mock())
            for (J w : rows) {
              String action = mv ? "REFRESH_MV" : "RETRY_LOAD";
              if (x.can(mv ? "mv.refresh" : "load.retry"))
                w.with(
                    mv ? "canRefresh" : "canRetry",
                    !engine.approved(c, w.s("id"), action).isEmpty());
            }
          return single
              ? found(rows.stream().filter(r -> r.s("id").equals(id)).findFirst().orElse(null))
              : x.page(rows);
        }
    }
  }
}

package com.starops;

import static com.starops.J.*;

import java.math.BigDecimal;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.function.*;
import java.util.regex.*;
import java.util.stream.*;
import org.springframework.stereotype.Component;

@Component
class StarRocks3322Adapter {
  final Settings cfg;
  final HttpClient http =
      HttpClient.newBuilder()
          .connectTimeout(Duration.ofSeconds(2))
          .followRedirects(HttpClient.Redirect.NEVER)
          .build();

  StarRocks3322Adapter(Settings cfg) {
    this.cfg = cfg;
  }

  Connection connect(String seed, Properties p) throws SQLException {
    return connect(seed, p, 6000);
  }

  Connection connect(String seed, Properties p, int timeout) throws SQLException {
    return connect(seed, p, timeout, false);
  }

  Connection connect(String seed, Properties p, int timeout, boolean collector)
      throws SQLException {
    if (p instanceof WebMonitor.Account account) {
      check(account.seeds.contains(seed), 422, "该连接未绑定此入口");
      seed = WebMonitor.destination(seed, cfg, Boolean.parseBoolean(account.getProperty("tls")));
    } else check(cfg.allowed(seed), 422, "地址未批准");
    Connection conn =
        DriverManager.getConnection(
            "jdbc:mysql://"
                + seed
                + "/?connectTimeout=2000&socketTimeout="
                + timeout
                + (collector ? "&includeThreadNamesAsStatementComment=true" : "")
                + "&allowMultiQueries=false&allowLoadLocalInfile=false&useInformationSchema=false&useServerPrepStmts=false&sslMode="
                + ("true".equals(p.getProperty("tls")) ? "VERIFY_IDENTITY" : "DISABLED"),
            p.getProperty("user"),
            p.getProperty("password"));
    // Only change this StarOps session. SHOW FRONTENDS/BACKENDS and NOW() follow it.
    try (Statement statement = conn.createStatement()) {
      statement.execute("SET time_zone = 'Asia/Shanghai'");
    } catch (SQLException e) {
      conn.close();
      throw e;
    }
    return conn;
  }

  // 仅会话管理和当前查询可使用本轮经已绑定入口发现的 FE。普通 JDBC 调用仍限于原入口。
  List<J> sessionQuery(Connection conn, String sql) throws SQLException {
    return query(conn, SqlSource.MARKER + sql);
  }

  Connection connectFe(J fe, Properties credentials, boolean collector) throws SQLException {
    String seed = fe.s("seed");
    if (!fe.b("discovered"))
      return collector ? connect(seed, credentials, 6000, true) : connect(seed, credentials);
    var account = (WebMonitor.Account) credentials;
    check(
        !account.clusterId.isBlank()
            && fe.s("engineId").startsWith(account.clusterId + ":")
            && seed.equals(fe.s("host") + ":" + fe.s("port")),
        409,
        "FE 身份与接入集群不符");
    var target =
        new WebMonitor.Account(
            List.of(seed),
            j(
                "username",
                account.getProperty("user"),
                "password",
                account.getProperty("password"),
                "tls",
                account.getProperty("tls")),
            account.getProperty("zone"));
    Connection conn = connect(seed, target, 5000, collector);
    try {
      var rows = query(conn, collector ? "SHOW FRONTENDS" : SqlSource.MARKER + "SHOW FRONTENDS");
      check(rows.stream().anyMatch(r -> matchesFe(fe, r)), 409, "FE 拓扑已变化，请刷新后重试");
      return conn;
    } catch (SQLException | RuntimeException ex) {
      conn.close();
      throw ex;
    }
  }

  static boolean matchesFe(J fe, J row) {
    return fe.s("engineId").equals(row.s("clusterid") + ":" + row.s("name"))
        && fe.s("host").equalsIgnoreCase(row.s("ip"))
        && fe.n("port") > 0
        && fe.n("port") == row.n("queryport");
  }

  String fetch(String address, String endpoint, Properties creds) throws Exception {
    valid(address.matches("[A-Za-z0-9.-]+:\\d{1,5}"));
    var req =
        HttpRequest.newBuilder(URI.create("http://" + address + endpoint))
            .timeout(Duration.ofSeconds(5));
    if (creds != null)
      req.header(
          "Authorization",
          "Basic "
              + Base64.getEncoder()
                  .encodeToString(
                      (creds.getProperty("user") + ":" + creds.getProperty("password"))
                          .getBytes(StandardCharsets.UTF_8)));
    var res = http.send(req.build(), HttpResponse.BodyHandlers.ofInputStream());
    try (var in = res.body()) {
      if (endpoint.startsWith("/api/query_detail")
          && (res.statusCode() == 401 || res.statusCode() == 403))
        throw fail(422, "NO_COLLECT_AUTH");
      check(res.statusCode() == 200, 503, "HTTP 来源不可用");
      byte[] out = in.readNBytes(8388609);
      valid(out.length <= 8388608);
      return new String(out, StandardCharsets.UTF_8);
    }
  }

  static List<J> query(Connection conn, String sql) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      stmt.setQueryTimeout(5);
      List<J> list = new ArrayList<>();
      if (!stmt.execute(sql)) return list;
      try (ResultSet rs = stmt.getResultSet()) {
        var m = rs.getMetaData();
        while (rs.next() && list.size() < 5000) {
          J row = j();
          for (int i = 1; i <= m.getColumnCount(); i++)
            row.with(m.getColumnLabel(i).toLowerCase(Locale.ROOT), rs.getString(i));
          list.add(row);
        }
        return list;
      }
    }
  }

  static Double pct(String v) {
    if (v.isBlank() || v.equalsIgnoreCase("NULL")) return null;
    try {
      double a = Double.parseDouble(v.replace("%", "").trim());
      return a >= 0 && a <= 100 ? a : null;
    } catch (Exception e) {
      return null;
    }
  }

  static Long bytes(String s) {
    Matcher m =
        Pattern.compile("([0-9.]+)\\s*([KMGTPE]?)B", Pattern.CASE_INSENSITIVE).matcher(s.strip());
    if (!m.matches()) return null;
    return (long)
        (Double.parseDouble(m.group(1))
            * Math.pow(
                1024,
                " KMGTPE".indexOf(m.group(2).toUpperCase()) < 1
                    ? 0
                    : " KMGTPE".indexOf(m.group(2).toUpperCase())));
  }

  static String instant(String value, ZoneId zone) {
    try {
      var dt = LocalDateTime.parse(value.replace(' ', 'T'));
      return zone.getRules().getValidOffsets(dt).size() == 1
          ? iso(dt.atZone(zone).toInstant().toEpochMilli())
          : null;
    } catch (Exception e) {
      return null;
    }
  }

  static long cursor(long max) {
    return Math.max(0, max - 5000000000L);
  }

  static J node(J r, boolean fe, ZoneId zone) {
    String kind = fe ? "FE" : "BE",
        id = fe ? r.s("clusterid") + ":" + r.s("name") : r.s("backendid");
    valid(
        !id.isBlank()
            && !r.s("ip").isBlank()
            && r.n("httpport") > 0
            && r.containsKey("alive")
            && (!fe
                || r.containsKey("clusterid") && r.containsKey("name") && r.containsKey("role")));
    String start = instant(r.s(fe ? "starttime" : "laststarttime"), zone);
    return j(
        "kind",
        kind,
        "engineId",
        id,
        "name",
        fe ? r.s("name") : "BE-" + id,
        "role",
        fe ? r.s("role") : "BACKEND",
        "host",
        r.s("ip"),
        "servicePort",
        r.n(fe ? "editlogport" : "heartbeatport"),
        "queryPort",
        fe ? r.n("queryport") : null,
        "httpPort",
        r.n("httpport"),
        "alive",
        r.b("alive"),
        "engineVersion",
        r.s("version"),
        "lastHeartbeat",
        instant(r.s("lastheartbeat"), zone),
        "startedAt",
        start,
        "journal",
        r.get("replayedjournalid"),
        "cpuPct",
        pct(r.s("cpuusedpct")),
        "memPct",
        pct(r.s("memusedpct")),
        "diskPct",
        pct(r.s("usedpct")),
        "maxDiskPct",
        pct(r.s("maxdiskusedpct")),
        "totalBytes",
        bytes(r.s("totalcapacity")),
        "freeBytes",
        bytes(r.s("availcapacity")),
        "tabletCount",
        r.get("tabletnum"));
  }

  static J stream(J r, ZoneId zone, boolean calibrated) {
    if (!in(r.s("type"), "STREAM_LOAD", "PARALLEL_STREAM_LOAD")
        || !r.s("state").equals("FINISHED")
        || r.n("txn_id") <= 0
        || r.s("db_name").isBlank()) return null;
    String finished = instant(r.s("end_time_ms"), zone);
    if (finished == null) return null;
    return j(
        "txn",
        r.s("db_name") + ":" + r.s("txn_id"),
        "at",
        finished,
        "amount",
        calibrated && r.n("num_load_bytes", -1) >= 0 ? r.n("num_load_bytes") : null);
  }

  static List<J> loads(Connection conn) throws Exception {
    Set<String> fields =
        query(conn, "desc information_schema.loads").stream()
            .map(r -> r.s("field").toLowerCase(Locale.ROOT))
            .collect(Collectors.toSet());
    if (fields.containsAll(List.of("id", "db_name", "table_name", "progress")))
      return query(
          conn,
          "select id as job_id,db_name as"
              + " database_name,table_name,label,state,type,sink_rows,create_time,load_finish_time,progress"
              + " from information_schema.loads order by create_time desc limit 500");
    valid(fields.containsAll(List.of("database_name", "job_id")));
    return query(conn, LOAD);
  }

  static final String LOAD =
      "select job_id,label,database_name,state,type,sink_rows,create_time,load_finish_time from"
          + " information_schema.loads order by create_time desc limit 500";
  static final String STREAM =
      "select"
          + " id,txn_id,db_name,table_name,label,type,state,num_rows_normal,num_load_bytes,create_time_ms,end_time_ms"
          + " from information_schema.stream_loads order by id desc limit 500";
  static final String MV =
      "select"
          + " materialized_view_id,table_schema,table_name,refresh_type,last_refresh_start_time,last_refresh_duration,last_refresh_state,materialized_view_definition"
          + " from information_schema.materialized_views limit 500";
  static final String TABLES =
      "select table_schema,table_name,data_length from information_schema.tables where"
          + " table_type='BASE TABLE' and table_schema not in"
          + " ('information_schema','sys','_statistics_') order by data_length desc limit 1000";

  static String ident(String name) {
    valid(name.matches("[\\p{L}0-9_-]{1,128}"));
    return "\u0060" + name + "\u0060";
  }

  static J storage(Connection conn) throws Exception {
    List<J> tables = new ArrayList<>();
    J parts = j();
    for (J row : query(conn, TABLES)) {
      String db = row.s("table_schema"),
          name = row.s("table_name"),
          id =
              new BigDecimal(new java.math.BigInteger(hex(List.of(db, name)).substring(0, 14), 16))
                  .toPlainString();
      J table =
          j(
              "id",
              id,
              "name",
              name,
              "database",
              db,
              "asOf",
              time(),
              "dataBytes",
              row.containsKey("data_length") ? row.n("data_length") : null);
      tables.add(table);
      if (tables.size() <= 30)
        try {
          List<J> ps = new ArrayList<>();
          for (J p : query(conn, "SHOW PARTITIONS FROM " + ident(db) + "." + ident(name))) {
            ps.add(
                j(
                    "id",
                    p.s("partitionid"),
                    "name",
                    p.s("partitionname"),
                    "dataBytes",
                    bytes(p.s("datasize")),
                    "replicas",
                    p.n("replicationnum"),
                    "tablets",
                    p.n("buckets"),
                    "asOf",
                    time()));
          }
          parts.put(id, ps);
          table.with(
              "partitionCount",
              ps.size(),
              "tabletCount",
              ps.stream().mapToLong(p -> p.n("tablets")).sum(),
              "replicaCount",
              ps.stream().mapToLong(p -> p.n("tablets") * p.n("replicas")).sum());
        } catch (Exception ignored) {
        }
    }
    return j("tables", tables, "parts", parts);
  }
}

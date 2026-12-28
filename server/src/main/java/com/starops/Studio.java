package com.starops;

import static com.starops.J.*;
import static com.starops.StarRocks3322Adapter.*;

import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.regex.*;
import org.springframework.stereotype.Component;

/** 编辑器复用集群接入账号，仅提交单条 SELECT。业务日志仍使用原来的日志表配置。 */
@Component
class Studio {
  static Map<String, String> tableComments(Connection c, String database) {
    ident(database);
    Map<String, String> comments = new HashMap<>();
    try {
      for (J row :
          query(
              c,
              SqlSource.MARKER
                  + "select TABLE_NAME, TABLE_COMMENT from information_schema.tables where"
                  + " TABLE_SCHEMA='"
                  + database
                  + "' and TABLE_COMMENT <> '' limit 5000")) {
        comments.put(row.s("table_name"), safe(row.s("table_comment").strip()));
      }
    } catch (SQLException ignored) {
      // Comments are optional for accounts that can only read column metadata.
    }
    return comments;
  }

  static boolean canQuery(Request x) {
    return x.admin() || x.can("sql.clusterQuery") && x.grant.s("scopeMode").equals("ALL");
  }

  J hints(Request x, String seed, Properties p) throws SQLException {
    check(canQuery(x), 403, "未授权使用集群账号查询");
    try (Connection c = sr.connect(seed, p, 12000)) {
      String database = x.p.s("db");
      if (database.isEmpty()) {
        var first =
            query(
                c,
                SqlSource.MARKER
                    + "select table_schema as db_name from information_schema.tables where"
                    + " table_schema not in ('information_schema','sys','_statistics_') order by"
                    + " table_schema limit 1");
        if (first.isEmpty()) return j("items", List.of());
        database = first.getFirst().s("db_name");
      }
      ident(database);
      var rows =
          query(
              c,
              SqlSource.MARKER
                  + "select TABLE_NAME as object, COLUMN_NAME as name, DATA_TYPE as type,"
                  + " COLUMN_COMMENT from information_schema.columns where TABLE_SCHEMA='"
                  + database
                  + "' order by TABLE_NAME, ORDINAL_POSITION limit 5000");
      var comments = tableComments(c, database);
      for (J row : rows) {
        String comment = safe(row.s("column_comment").strip());
        row.remove("column_comment");
        if (!comment.isEmpty()) row.with("columnComment", comment);
        // Only the first field needs to carry the table description.
        String label = comments.remove(row.s("object"));
        if (label != null) row.with("tableComment", label);
      }
      return j("database", database, "items", rows, "partial", rows.size() == 5000);
    }
  }

  final Settings cfg;
  final Db db;
  final StarRocks3322Adapter sr;

  Studio(Settings cfg, Db db, StarRocks3322Adapter sr) {
    this.cfg = cfg;
    this.db = db;
    this.sr = sr;
  }

  private Properties logCredentials(Request x) {
    Properties p = cfg.secret("editor_" + x.c + "_" + x.uid());
    if (!x.admin())
      check(
          x.grant.s("scopeMode").equals("ALL")
              || x.grant.s("scopeMode").equals("DB")
                  && x.grant.strings("values").contains(p.getProperty("database"))
              || x.grant.s("scopeMode").equals("ACCOUNT")
                  && x.grant.strings("values").contains(p.getProperty("user")),
          403,
          "执行身份不在授权范围");
    check(
        p.getProperty("user", "").matches("[a-zA-Z0-9_]{1,64}")
            && !in(p.getProperty("user").toLowerCase(), "admin", "root")
            && !p.getProperty("password", "").isEmpty(),
        422,
        "请使用专用只读账号，不支持 root 或 admin");
    ident(p.getProperty("database", ""));
    return p;
  }

  private Connection logConnection(Properties p, String seed) throws SQLException {
    Connection c = sr.connect(seed, p, 12000);
    try {
      String schema = p.getProperty("database");
      var grants = query(c, "show grants");
      check(
          !grants.isEmpty()
              && grants.stream()
                  .allMatch(
                      g ->
                          g.s("grants")
                                  .replace("\u0060", "")
                                  .matches(
                                      "(?i)^grant select on (all (tables|views) in database "
                                          + Pattern.quote(schema)
                                          + "|(table|view) "
                                          + Pattern.quote(schema)
                                          + "[.][a-z0-9_]+) to user .+$")
                              && !g.s("grants").toLowerCase().contains("grant option")),
          403,
          "业务日志只接受指定库的直接 SELECT 授权，请核对账号");
      query(c, "use " + ident(schema));
      query(c, "set query_timeout=10");
      return c;
    } catch (Exception e) {
      c.close();
      throw e;
    }
  }

  // 保留用户写的 LIMIT。行数上限由 JDBC 和结果读取逻辑共同约束。
  private static final Pattern TEXT = Pattern.compile("'(?:''|[^'])*+'|\"(?:\"\"|[^\"])*+\"");
  private static final Pattern UNSAFE =
      Pattern.compile(
          "(?i)\\b(into|outfile|dumpfile|export|insert|update|delete|create|alter|drop|truncate|grant|revoke|load|call|execute|set|sleep|benchmark|files|external_query|load_file|http_request)\\b");

  static String statement(String raw) {
    String sql = raw.strip().replaceFirst(";\\s*$", "");
    check(
        sql.matches("(?is)^select\\b.+") && !sql.contains("\\") && sql.indexOf(0) < 0,
        422,
        "仅允许执行单条 SELECT，不支持变更语句或转义符");
    String code = TEXT.matcher(sql).replaceAll("?");
    check(
        !code.matches("(?s).*(;|#|--|/\\*|\\*/|@|'|\").*") && !UNSAFE.matcher(code).find(),
        422,
        "仅允许单条 SELECT，不能包含变更、导出、变量或注释。多条 SQL 请选中一条运行");
    return sql;
  }

  J run(Request x, String seed, Properties p) throws Exception {
    check(canQuery(x), 403, "未授权使用集群账号查询");
    String q = statement(x.b.s("sql"));
    String database = x.b.s("database");
    String identity = p.getProperty("user");
    x.detail.with("identity", identity, "database", database);
    int max = (int) x.b.n("limit");
    long start = now();
    String queryId = null;
    List<String> cols = new ArrayList<>();
    List<J> records = new ArrayList<>();
    boolean partial = false;
    String status = "SUCCESS";
    String message = "执行完成";
    try (Connection conn = sr.connect(seed, p, 12000)) {
      if (!database.isBlank()) query(conn, "use " + ident(database));
      query(conn, "set query_timeout=10");
      try (Statement stmt = conn.createStatement()) {
        stmt.setQueryTimeout(10);
        stmt.setMaxRows(max + 1);
        try (ResultSet rs = stmt.executeQuery(q)) {
          int width = rs.getMetaData().getColumnCount();
          check(width <= 128, 422, "结果超过 128 列，请指定需要的字段");
          for (int i = 1; i <= width; i++) cols.add(rs.getMetaData().getColumnLabel(i));
          int size = 0;
          while (rs.next()) {
            if (records.size() >= max || size >= 1048576) {
              partial = true;
              break;
            }
            var cells = new ArrayList<String>();
            for (int i = 1; i <= width; i++) {
              String v = Objects.toString(rs.getString(i), "NULL");
              if (v.length() > 4096) {
                v = v.substring(0, 4096) + "…";
                partial = true;
              }
              size += v.length();
              cells.add(v);
            }
            if (size > 1048576) {
              partial = true;
              break;
            }
            records.add(j("cells", cells));
          }
        }
      }
      try {
        queryId =
            query(conn, SqlSource.MARKER + "select last_query_id() as qid").getFirst().s("qid");
      } catch (Exception ignored) {
      }
    } catch (SQLException ex) {
      status = "FAILED";
      partial = false;
      String reason = Objects.toString(ex.getMessage(), "").toLowerCase(Locale.ROOT);
      if (reason.matches("(?s).*(access denied|permission|privilege|not authorized).*"))
        message = "集群接入账号权限不足，请核对所选库表的 SELECT 授权";
      else if (reason.contains("timeout") || reason.contains("timed out")) message = "查询超时，请缩小结果范围";
      else if (reason.contains("no database selected")) message = "请选择数据库或使用 库名.表名";
      else message = "查询失败，请核对数据库、表名、字段和 SQL 语法（错误码 " + ex.getErrorCode() + "）";
      records.clear();
      cols.clear();
    }
    long spent = now() - start;
    db.run(
        "insert into"
            + " editor_history(cluster_id,actor_id,happened_at,summary,elapsed_ms,row_count,status,query_id)"
            + " values(?,?,now(3),?,?,?,?,?)",
        x.c,
        x.uid(),
        Queries.mask(q),
        spent,
        records.size(),
        status,
        queryId);
    x.detail.with("queryId", queryId, "status", status, "rows", records.size());
    return j(
        "status",
        status,
        "message",
        partial ? "达到结果上限，已截断" : message,
        "partial",
        partial,
        "identity",
        identity,
        "database",
        database,
        "columns",
        cols,
        "items",
        records,
        "queryId",
        queryId,
        "elapsedMs",
        spent,
        "limit",
        max);
  }

  J business(Request x, String seed) throws Exception {
    Properties p = logCredentials(x);
    String table = ident(p.getProperty("logTable", ""));
    ZoneId z = ZoneId.of(p.getProperty("zone", BEIJING.getId()));
    try (var conn = logConnection(p, seed)) {
      String sql =
          "select event_time as et,level,message from "
              + table
              + " where event_time>=? and event_time<? and locate(?,message)>0 order by event_time"
              + " desc limit 1001";
      List<J> items = new ArrayList<>();
      try (var ps = conn.prepareStatement(sql)) {
        ps.setString(1, Queries.dateLiteral(x.from(), z));
        ps.setString(2, Queries.dateLiteral(x.to(), z));
        ps.setString(3, x.p.s("keyword"));
        ps.setQueryTimeout(8);
        try (var rs = ps.executeQuery()) {
          while (rs.next())
            items.add(
                j(
                    "at",
                    instant(rs.getString(1), z),
                    "level",
                    rs.getString(2),
                    "message",
                    safe(Objects.toString(rs.getString(3), ""))));
        }
      }
      return j(
          "items",
          items.stream().limit(1000).toList(),
          "partial",
          items.size() > 1000,
          "message",
          "业务表按事件时间筛选，最多 1000 条");
    }
  }

  J history(Request x, java.util.function.Supplier<Properties> monitor) {
    var rows =
        db.rows(
            "select h.id,h.happened_at as \u0060at\u0060,h.summary,h.elapsed_ms"
                + " elapsedMs,h.row_count rowCount,h.status,h.query_id queryId,(select min(q.id)"
                + " from query_exec q where q.cluster_id=h.cluster_id and q.query_id=h.query_id)"
                + " target from editor_history h where h.cluster_id=? and h.actor_id=? order by"
                + " h.id desc limit 100",
            x.c,
            x.uid());
    if (!x.grant.s("scopeMode").equals("ALL")) rows.forEach(r -> r.remove("target"));
    J out = j("items", rows);
    if (!canQuery(x)) return out.with("message", "请联系管理员授予当前集群的「使用集群账号查询」权限");
    try {
      return out.with("identity", monitor.get().getProperty("user"));
    } catch (Fault e) {
      return out.with("message", "请在「集群接入」检查数据库账号和密码");
    }
  }
}

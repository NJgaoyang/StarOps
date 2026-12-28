package com.starops;

import static com.starops.J.*;
import static com.starops.StarRocks3322Adapter.*;

import java.sql.*;
import java.util.*;

final class Discovery {
  static final List<String> TABLES =
      List.of("auditTable", "attemptTable", "latencyTable", "replicaProbeTable");
  static final String CANDIDATES =
      """
      select table_schema,table_name from information_schema.columns
      where table_schema not in ('information_schema','sys','_statistics_')
      and lower(column_name) in ('query_id','queryid','attempt_id','start_ms')
      group by table_schema,table_name
      order by (lower(table_name) like '%audit%') desc,table_schema,table_name limit 64
      """;
  static final String SMALL =
      """
      select table_schema,table_name from information_schema.tables
      where table_schema not in ('information_schema','sys','_statistics_')
      and table_type='BASE TABLE' and lower(engine) in ('starrocks','olap')
      order by data_length is null,data_length,table_schema,table_name limit 8
      """;

  static String qualified(String name) {
    String[] parts = name.split("\\.", -1);
    valid(parts.length == 2);
    return ident(parts[0]) + "." + ident(parts[1]);
  }

  static String name(J row) {
    String name = row.s("table_schema") + "." + row.s("table_name");
    qualified(name);
    return name;
  }

  static Map<String, String> columns(Connection conn, String table) throws SQLException {
    Map<String, String> fields = new HashMap<>();
    for (J row : query(conn, "DESC " + qualified(table))) {
      String col = row.s("field");
      fields.put(col.toLowerCase(Locale.ROOT), col);
    }
    return fields;
  }

  static String auditSelect(Map<String, String> fields, boolean refs) {
    List<String> columns = new ArrayList<>();
    for (String key :
        List.of(
            "QueryId",
            "Timestamp",
            "Time",
            "User",
            "Db",
            "State",
            "ScanBytes",
            "ScanRows",
            "ReturnRows",
            "Stmt",
            "Digest",
            "ReferencedDbs")) {
      if (key.equals("ReferencedDbs") && !refs) continue;
      String actual = fields.get(key.toLowerCase(Locale.ROOT));
      if (actual == null)
        actual = fields.get(key.replaceAll("([a-z])([A-Z])", "$1_$2").toLowerCase(Locale.ROOT));
      if (actual == null && key.equals("Time"))
        actual = fields.getOrDefault("querytime", fields.get("query_time"));
      if (actual == null && !key.equals("Digest")) return "";
      columns.add((actual == null ? "NULL" : ident(actual)) + " AS " + ident(key));
    }
    for (String col :
        List.of("engine_id", "fe_ip", "feip", "fe_host", "fehost", "fe_name", "fename")) {
      if (fields.containsKey(col)) {
        columns.add(ident(fields.get(col)) + " AS StarOpsFE");
        break;
      }
    }
    for (String col : List.of("is_query", "isquery")) {
      if (fields.containsKey(col)) {
        columns.add(ident(fields.get(col)) + " AS StarOpsQuery");
        break;
      }
    }
    return String.join(",", columns);
  }

  static String identify(Map<String, String> fields) {
    if (fields.keySet().containsAll(List.of("attempt_id", "sent_at"))) return "attemptTable";
    if (fields
        .keySet()
        .containsAll(List.of("start_ms", "engine_id", "complete", "sample_count", "bins")))
      return "latencyTable";
    return auditSelect(fields, false).isEmpty() ? "" : "auditTable";
  }

  static String error(Exception e) {
    if (e instanceof SQLException sql) {
      if (in("" + sql.getErrorCode(), "1045", "1142", "1227", "5203")
          || sql.getMessage() != null
              && sql.getMessage().toLowerCase(Locale.ROOT).contains("denied")) return "DENIED";
      if (sql instanceof SQLTimeoutException) return "TIMEOUT";
      return "SQL_PROBE_FAILED";
    }
    return e instanceof Fault ? "INVALID_COLUMNS" : e.getClass().getSimpleName();
  }

  static J replicas(Connection conn, String table) throws SQLException {
    List<J> rows = query(conn, "ADMIN SHOW REPLICA STATUS FROM " + qualified(table));
    check(!rows.isEmpty() && rows.getFirst().containsKey("status"), 422, "无副本信息");
    long bad = rows.stream().filter(r -> !r.s("status").equalsIgnoreCase("OK")).count();
    return j("replicaProbeTable", table, "checked", rows.size(), "abnormal", bad);
  }

  static J inspect(Connection conn, Properties options) {
    J result = j("at", now());
    Map<String, Map<String, String>> candidates = new LinkedHashMap<>();
    String discoveryError = "";
    try {
      for (J row : query(conn, CANDIDATES)) {
        if (candidates.size() >= 20) break;
        try {
          String table = name(row);
          candidates.put(table, columns(conn, table));
        } catch (Exception ignored) {
          /* One unsupported object must not block other tables. */
        }
      }
    } catch (Exception e) {
      discoveryError = error(e);
    }
    for (String key : TABLES) {
      if (key.equals("replicaProbeTable")) continue;
      String explicit = options.getProperty(key, "");
      String reason = discoveryError;
      List<String> names =
          explicit.isEmpty() ? new ArrayList<>(candidates.keySet()) : List.of(explicit);
      for (String t : names) {
        try {
          var fields = candidates.containsKey(t) ? candidates.get(t) : columns(conn, t);
          if (!key.equals(identify(fields))) {
            if (!explicit.isBlank()) reason = "INVALID_COLUMNS";
            continue;
          }
          String projection =
              switch (key) {
                case "auditTable" ->
                    auditSelect(
                        fields, Boolean.parseBoolean(options.getProperty("verifiedReferences")));
                case "attemptTable" -> "attempt_id,sent_at";
                default -> "start_ms,engine_id,complete,sample_count,bins";
              };
          valid(!projection.isEmpty());
          query(conn, "select " + projection + " from " + qualified(t) + " limit 0");
          result.with(key, t);
          if (key.equals("auditTable")) result.with("auditFields", fields);
          break;
        } catch (Exception e) {
          reason = error(e);
        }
      }
      if (!result.containsKey(key) && !reason.isEmpty()) result.with(key + "Error", reason);
    }
    String manual = options.getProperty("replicaProbeTable", "");
    try {
      var list = manual.isEmpty() ? query(conn, SMALL) : List.of(j());
      String reason = "NO_REPLICA_TABLE";
      for (J r : list) {
        try {
          result.merge(replicas(conn, manual.isEmpty() ? name(r) : manual));
          break;
        } catch (Exception e) {
          reason = e instanceof Fault ? "NO_REPLICA_ROWS" : error(e);
        }
      }
      if (!result.containsKey("checked")) result.with("replicaProbeTableError", reason);
    } catch (Exception e) {
      result.with("replicaProbeTableError", error(e));
    }
    return result;
  }

  static List<J> summary(J result) {
    List<J> out = new ArrayList<>();
    for (String key : TABLES) {
      String label =
          switch (key) {
            case "auditTable" -> "SQL 审计表";
            case "attemptTable" -> "写入请求表";
            case "latencyTable" -> "耗时分布表";
            default -> "副本状态";
          };
      boolean ok = result.containsKey(key);
      String reason = result.s(key + "Error");
      String note =
          ok
              ? result.s(key)
              : switch (reason) {
                case "DENIED" -> "读取权限不足，请核对监控账号授权";
                case "INVALID_COLUMNS" -> "字段不匹配，请核对表结构";
                case "NO_REPLICA_ROWS" -> "未返回副本，请选择有数据的本地表";
                case "", "NO_REPLICA_TABLE" -> "未发现可用表，可在采集配置中指定";
                default -> "探测失败，请核对表名、网络和权限";
              };
      if (ok && key.equals("replicaProbeTable"))
        note += " · 抽查 " + result.n("checked") + " 个副本，异常 " + result.n("abnormal") + " 个";
      out.add(
          j(
              "name",
              label,
              "status",
              !ok
                  ? (reason.isEmpty() || reason.equals("NO_REPLICA_TABLE")
                      ? "NOT_CONFIGURED"
                      : "FAILED")
                  : key.equals("replicaProbeTable") && result.n("abnormal") > 0
                      ? "WARNING"
                      : "PASS",
              "note",
              note));
    }
    return out;
  }
}

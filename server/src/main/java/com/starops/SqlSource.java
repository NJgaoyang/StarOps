package com.starops;

import static com.starops.J.*;

import java.util.*;

final class SqlSource {
  static final String NAME = "StarOpsCollector_v1";
  static final String MARKER = "/* Java thread: " + NAME + " */";

  // Used only for presentation. SQL text, including a forged comment, never grants privileges.
  static String classify(J row) {
    if (row.s("sql").stripLeading().startsWith(MARKER)) return "COLLECTOR";
    return row.b("collectorSetup") ? "INFERRED" : "BUSINESS";
  }

  // Connector/J issues these three statements before it starts including the thread comment.
  // Require the same FE client socket, account, batch and a near-simultaneous marked statement.
  static void correlate(List<J> rows) {
    Map<String, Long> next = new HashMap<>();
    for (int i = rows.size() - 1; i >= 0; i--) {
      J r = rows.get(i);
      String socket = r.s("auditClient");
      if (!socket.matches(".+:[0-9]{1,5}")) continue;
      String k = socket + "|" + r.s("account");
      long t = ms(r.s("startedAt"));
      if (classify(r).equals("COLLECTOR")) next.put(k, t);
      else if (next.containsKey(k)) {
        long gap = next.get(k) - t;
        String text = r.s("sql");
        if (gap >= 0
            && gap <= 3000
            && (text.equals("SET NAMES utf8mb4")
                || text.equals("SET character_set_results = NULL")
                || text.startsWith("/* mysql-connector-j-")
                    && text.contains(
                        "*/SELECT @@session.auto_increment_increment AS"
                            + " auto_increment_increment,"))) r.with("collectorSetup", true);
        else next.remove(k);
      }
    }
  }

  // Use the same masked text for old and new rows. Never infer a human identity or
  // change retention, access control or the collector marker from the statement shape.
  private static final String PROBE =
      "lower(rtrim(trim(trailing ';' from coalesce(sql_masked,''))))"
          + " in ('select ?', 'select @@version_comment limit ?')";
  private static final String DML =
      "lower(substring_index(sql_masked,' ',1)) in ('insert','update','delete','truncate')";
  static final String DISPLAY =
      "case when sql_class<>'BUSINESS' then sql_class when "
          + PROBE
          + " then 'PROBE' when "
          + DML
          + " then 'DML' else 'BUSINESS' end";

  // 统计审计中的实际读写。历史版本的交互页面未给辅助 SQL 打标，按其特征排除。
  static final String BUSINESS_SQL =
      "sql_class='BUSINESS' and not ("
          + PROBE
          + ") and ("
          + DML
          + " "
          + """
  or (
    (source_flags->>'$.isQuery'='true' or
     (source_flags->>'$.isQuery' is null and lower(trim(sql_masked)) regexp '^(select|with|explain)([[:space:](]|$)'))
    and lower(rtrim(trim(trailing ';' from sql_masked))) not in
      ('select ? limit ?', 'select connection_id()', 'select connection_id() as cid',
       'select last_query_id() as qid','select current_user()')
    and lower(sql_masked) not like 'select @@%'
    and lower(sql_masked) not like 'select table_schema as db_name from information_schema.tables %'
    and lower(sql_masked) not like 'select table_name as object, column_name as name,%from information_schema.columns %'
    and lower(sql_masked) not like 'select table_name, table_comment from information_schema.tables %'
  ))
""";

  static String predicate(J p) {
    return switch (p.s("sqlScope", "BUSINESS")) {
      case "ALL" -> "";
      case "BUSINESS" -> " and sql_class='BUSINESS' and not (" + PROBE + ")";
      case "PROBE" -> " and sql_class='BUSINESS' and " + PROBE;
      case "DML" -> " and sql_class='BUSINESS' and " + DML;
      case "COLLECTOR" -> " and sql_class in ('COLLECTOR','INFERRED')";
      default -> throw fail(400, "SQL 类型无效");
    };
  }
}

package com.starops;

import java.sql.*;
import java.util.*;
import java.util.regex.*;
import java.util.stream.*;

/** Pre-boot read-only check. Does not initialize Spring, Flyway or scheduling. */
final class Doctor {
  static void verify(String mode) {
    boolean upgrade = "upgrade".equals(mode);
    String url = System.getenv("STAROPS_MYSQL_URL");
    Properties p = new Properties();
    p.setProperty("user", System.getenv("STAROPS_MYSQL_USER"));
    p.setProperty("password", System.getenv("STAROPS_MYSQL_PASSWORD"));
    p.setProperty("connectTimeout", "3000");
    p.setProperty("socketTimeout", "5000");
    try (Connection c = DriverManager.getConnection(url, p);
        Statement s = c.createStatement()) {
      s.execute("SET time_zone = '+08:00'");
      c.setReadOnly(true);
      try (var clock = s.executeQuery("select @@session.time_zone, now(3)")) {
        clock.next();
        System.out.println("元数据库会话时区 " + clock.getString(1) + " · 北京时间 " + clock.getString(2));
      }
      String db = c.getCatalog();
      if (db == null || !db.matches("[A-Za-z0-9_]+")) throw new SQLException("schema");
      var needed =
          new TreeSet<>(
              List.of(
                  "SELECT",
                  "INSERT",
                  "UPDATE",
                  "DELETE",
                  "CREATE",
                  "ALTER",
                  "INDEX",
                  "DROP",
                  "REFERENCES"));
      try (var rs = s.executeQuery("show grants")) {
        while (rs.next()) {
          String grant = rs.getString(1).replace("\u0060", "").toUpperCase(Locale.ROOT);
          Matcher m =
              Pattern.compile(
                      "^GRANT (.+) ON (\\*|"
                          + Pattern.quote(db.toUpperCase(Locale.ROOT))
                          + ")\\.\\* TO ")
                  .matcher(grant);
          if (m.find()) {
            if (m.group(1).equals("ALL PRIVILEGES")) needed.clear();
            else needed.removeAll(Arrays.asList(m.group(1).split(", *")));
          }
        }
      }
      System.out.println(
          "管理库连接正常 · "
              + db
              + " · "
              + (needed.isEmpty() ? "已确认常用读写与迁移权限" : "直接授权未确认 " + needed + "，请复核角色和迁移权限"));
      if ("fresh".equals(mode)) {
        if (count(s, "select count(*) from information_schema.tables where table_schema=database()")
            > 0) {
          System.err.println("初次安装需要空管理库，已有环境请按升级流程部署");
          System.exit(3);
        }
        return;
      }
      long tables =
          count(
              s,
              "select count(*) from information_schema.tables where table_schema=database() and"
                  + " table_name='flyway_schema_history'");
      if (tables == 0) {
        System.out.println("未初始化迁移记录");
        if (upgrade) System.exit(3);
        return;
      }
      long v =
          count(
              s,
              "select max(cast(version as unsigned)) from flyway_schema_history where success=1");
      long bad = count(s, "select count(*) from flyway_schema_history where success=0");
      long tasks = count(s, "select count(*) from op_task where ended_at is null");
      long review =
          count(s, "select count(*) from cluster_guard where guard_state not in ('FREE','IDLE')");
      if (v >= 7) tasks += count(s, "select count(*) from fleet_job where locked_site is not null");
      System.out.println(
          "迁移 V" + v + " → 发行 V10 · 迁移失败 " + bad + " · 在途 " + tasks + " · 互斥或待核对 " + review);
      if (upgrade && (tasks + review + bad != 0 || v > 10 || !needed.isEmpty())) System.exit(3);
    } catch (SQLException e) {
      System.err.println(
          "管理库检查失败 · SQLState "
              + e.getSQLState()
              + " / "
              + e.getErrorCode()
              + " · 核对网络、库名、账号、权限及旧版表结构");
      System.exit(2);
    }
  }

  static long count(Statement s, String q) throws SQLException {
    try (var r = s.executeQuery(q)) {
      r.next();
      return r.getLong(1);
    }
  }
}

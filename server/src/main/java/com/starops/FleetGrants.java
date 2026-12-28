package com.starops;

import static com.starops.J.*;
import static com.starops.StarRocks3322Adapter.*;

import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.*;
import java.util.*;
import java.util.function.Consumer;

final class FleetGrants {
  final FleetTarget t;
  final String action, user, role, priv, table, who, subject, object;
  final boolean users, roles, assignment, grant, positive;

  FleetGrants(FleetTarget t, J b) {
    this.t = t;
    action = b.s("action");
    user = b.s("user");
    role = b.s("role");
    priv = b.s("privilege");
    table = b.s("table");
    assignment = in(action, "ASSIGN", "UNASSIGN");
    grant = in(action, "GRANT", "REVOKE");
    positive = in(action, "CREATE_ROLE", "CREATE_USER", "ASSIGN", "GRANT");
    users = assignment || action.endsWith("_USER") || grant && !user.isBlank();
    roles = assignment || action.endsWith("_ROLE") || grant && !role.isBlank();
    valid(!grant || users ^ roles);
    if (users) principal(user);
    if (roles) principal(role);
    if (grant)
      valid(
          t.privileges.contains(priv)
              && (table.isEmpty() || table.matches("[a-zA-Z_][a-zA-Z0-9_]{0,63}")));
    who = "'" + user + "'@'%'";
    subject = users ? "USER " + who : "ROLE " + role;
    object =
        table.isEmpty()
            ? "ALL TABLES IN DATABASE " + ident(t.database)
            : "TABLE " + ident(t.database) + "." + ident(table);
  }

  void principal(String s) {
    check(
        s.startsWith(t.prefix) && !s.startsWith("starops_") && s.matches("[a-z][a-z0-9_]{2,31}"),
        422,
        "请使用该环境批准的账号或角色前缀");
  }

  String subjectName() {
    return users ? "用户 " + user : "角色 " + role;
  }

  static void write(Settings cfg, String key, String text) throws Exception {
    Path f = Path.of(cfg.secretDir(), key);
    Files.createFile(
        f, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
    Files.writeString(f, text);
  }

  J snapshot(Connection c) throws SQLException {
    boolean u =
        users && query(c, "SHOW ALL AUTHENTICATION").stream().anyMatch(r -> r.containsValue(who));
    boolean r =
        roles
            && query(c, "SHOW ROLES").stream()
                .anyMatch(row -> row.values().iterator().next().equals(role));
    var lines = new ArrayList<String>();
    if (users ? u : r)
      for (J row : query(c, users ? "SHOW GRANTS FOR " + who : "SHOW GRANTS FOR ROLE " + role))
        lines.add(row.s("grants").replace("\u0060", "").trim());
    Collections.sort(lines);
    return j("u", u, "r", r, "lines", lines);
  }

  boolean has(J snapshot) {
    if (assignment)
      return snapshot.strings("lines").stream()
          .anyMatch(
              l ->
                  l.startsWith("GRANT ")
                      && l.contains(" TO ")
                      && Arrays.asList(
                              l.substring(6, l.indexOf(" TO ")).replace("'", "").split(",\\s*"))
                          .contains(role));
    if (grant)
      return snapshot.strings("lines").stream()
          .anyMatch(
              l ->
                  l.startsWith("GRANT ")
                      && l.contains(" ON " + object.replace("\u0060", "") + " TO ")
                      && Arrays.asList(l.substring(6, l.indexOf(" ON ")).split(",\\s*"))
                          .contains(priv));
    return snapshot.b(users ? "u" : "r");
  }

  J plan(Connection c, String title, J base) throws SQLException {
    J s = snapshot(c);
    if (grant || assignment) check((!users || s.b("u")) && (!roles || s.b("r")), 422, "账号或角色不存在");
    if (grant && !table.isBlank())
      query(c, "show columns from " + ident(t.database) + "." + ident(table));
    check(has(s) != positive, 409, "当前已有目标状态");
    if (action.startsWith("DROP_")) check(s.strings("lines").isEmpty(), 409, "请先撤销直接权限或角色");
    String scope =
        grant
            ? (" · "
                + Map.of("SELECT", "查询", "INSERT", "插入", "UPDATE", "更新", "DELETE", "删除").get(priv)
                + " · "
                + t.database
                + "."
                + (table.isEmpty() ? "全部表" : table))
            : "";
    return FleetTarget.plan(
        title + (assignment ? role + " · " : "") + subjectName() + scope,
        base.with("access", s),
        "验证身份、范围及当前直接授权",
        action.equals("CREATE_USER") ? "生成独立随机密码，仅写入服务器私有凭据目录" : "执行单项权限变更",
        "重新连接并核对身份或授权记录");
  }

  void apply(Connection c, String job, Consumer<String> log) throws Exception {
    log.accept(FleetTarget.actionName(action) + " · " + subjectName());
    String command =
        switch (action) {
          case "CREATE_USER" -> {
            String key = "fleet_login_" + t.site + "_" + job;
            String pw = token();
            write(
                t.cfg,
                key,
                "user=" + user + "\ndatabase=" + t.database + "\npassword=" + pw + "\n");
            log.accept("凭据文件 · " + key);
            yield "CREATE USER " + who + " IDENTIFIED BY '" + pw + "'";
          }
          case "DROP_USER" -> "DROP USER " + who;
          case "CREATE_ROLE" -> "CREATE ROLE " + role;
          case "DROP_ROLE" -> "DROP ROLE " + role;
          case "ASSIGN" -> "GRANT " + role + " TO USER " + who;
          case "UNASSIGN" -> "REVOKE " + role + " FROM USER " + who;
          case "GRANT", "REVOKE" ->
              action + " " + priv + " ON " + object + (positive ? " TO " : " FROM ") + subject;
          default -> throw fail(400, "不支持的变更");
        };
    query(c, command);
  }

  boolean verified(Connection c) throws SQLException {
    J s = snapshot(c);
    return (!(assignment || grant) || (!users || s.b("u")) && (!roles || s.b("r")))
        && has(s) == positive;
  }
}

package com.starops;

import static com.starops.J.*;
import static com.starops.StarRocks3322Adapter.*;

import java.sql.*;
import java.util.*;
import java.util.function.Consumer;

final class FleetTarget {
  final Properties p;
  final StarRocks3322Adapter sr;
  final Settings cfg;
  final ManagedDocker docker;
  final J reg;
  final String site, seed, database, prefix;
  final long until;
  final List<String> actions, versions, privileges;
  String engine = "", version = "";

  FleetTarget(String site, Settings cfg, StarRocks3322Adapter sr, J reg) {
    this.sr = sr;
    this.cfg = cfg;
    this.reg = reg;
    this.site = site;
    p = cfg.secret("fleet_" + site);
    docker = "DOCKER".equals(p.getProperty("kind")) ? new ManagedDocker(site, p) : null;
    valid(docker != null || "SQL".equals(p.getProperty("kind")));
    seed = docker != null ? docker.ip(10) + ":9030" : p.getProperty("seed", "");
    check(cfg.allowed(seed), 422, "入口未批准");
    database = p.getProperty("database", "");
    prefix = p.getProperty("prefix", "");
    valid(
        database.matches("[a-zA-Z][a-zA-Z0-9_]{0,63}")
            && prefix.matches("[a-z][a-z0-9]{1,15}_")
            && p.getProperty("ticket", "").matches("[a-zA-Z0-9_-]{3,60}"));
    until = Long.parseLong(p.getProperty("expires")) * 1000;
    versions = Arrays.asList(p.getProperty("versions", "").split(","));
    privileges = Arrays.asList(p.getProperty("privileges", "SELECT").split(","));
    valid(privileges.stream().allMatch(v -> in(v, "SELECT", "INSERT", "UPDATE", "DELETE")));
    actions =
        Arrays.stream(p.getProperty("actions", "").split(","))
            .filter(a -> !a.isBlank() && !a.equals("INSTALL"))
            .toList();
    if (docker != null)
      valid(
          p.getProperty("user", "").equals("root")
              && p.getProperty("password", "").matches("[a-f0-9]{32,64}")
              && versions.stream().allMatch(v -> v.matches("3\\.3\\.[0-9]{1,3}")));
  }

  J describe() {
    return j(
        "site",
        site,
        "ticket",
        p.getProperty("ticket"),
        "seed",
        seed,
        "clusterId",
        reg.get("id"),
        "kind",
        p.getProperty("kind"),
        "database",
        database,
        "prefix",
        prefix,
        "versions",
        versions,
        "actions",
        actions,
        "privileges",
        privileges,
        "expires",
        iso(until));
  }

  String digest(J plan) {
    return hex(List.of(new TreeMap<>(p), reg, plan));
  }

  Connection open() throws SQLException {
    return sr.connect(seed, p);
  }

  List<J> topology(Connection c) throws SQLException {
    var all = new ArrayList<>(query(c, "SHOW FRONTENDS"));
    all.addAll(query(c, "SHOW BACKENDS"));
    check(!all.isEmpty(), 422, "未取得节点");
    J leader =
        all.stream()
            .filter(n -> n.s("role").equals("LEADER"))
            .findFirst()
            .orElseThrow(() -> fail(422, "无 Leader"));
    engine = leader.s("clusterid");
    version = leader.s("version").split("-")[0];
    check(
        !engine.isEmpty() && (reg.s("engine").isBlank() || reg.s("engine").equals(engine)),
        409,
        "引擎标识变化");
    if (docker != null) {
      check(
          versions.contains(version) && leader.s("ip").equals(docker.ip(10)), 422, "版本或主节点不在托管范围");
      for (J n : all) {
        int i = docker.slot(n.s("ip"));
        check(
            n.b("alive")
                && n.s("version").split("-")[0].equals(version)
                && !n.b("systemdecommissioned")
                && !n.b("decommissioned")
                && (i == 10
                    ? n == leader
                    : i < 20 ? n.s("role").equals("OBSERVER") : n.containsKey("backendid")),
            422,
            "节点离线、迁移中或版本不一致");
      }
    }
    all.sort(Comparator.comparing(n -> n.s("ip")));
    return all;
  }

  List<String> members(List<J> nodes) {
    return nodes.stream().map(n -> n.s("ip") + "|" + n.s("backendid", n.s("name"))).toList();
  }

  static boolean auth(String action) {
    return in(
        action,
        "CREATE_USER",
        "DROP_USER",
        "CREATE_ROLE",
        "DROP_ROLE",
        "GRANT",
        "REVOKE",
        "ASSIGN",
        "UNASSIGN");
  }

  static String actionName(String a) {
    return switch (a) {
      case "UPGRADE" -> "引擎升级";
      case "ADD_BE" -> "扩容后端节点";
      case "REMOVE_BE" -> "缩容后端节点";
      case "ADD_OBSERVER" -> "扩容观察节点";
      case "REMOVE_OBSERVER" -> "缩容观察节点";
      case "GRANT" -> "授予权限";
      case "REVOKE" -> "撤销权限";
      case "CREATE_USER" -> "创建用户";
      case "DROP_USER" -> "删除用户";
      case "CREATE_ROLE" -> "创建角色";
      case "DROP_ROLE" -> "删除角色";
      case "ASSIGN" -> "分配角色";
      case "UNASSIGN" -> "取消角色";
      default -> throw fail(400, "未知操作");
    };
  }

  J plan(J b) {
    String a = b.s("action"), v = b.s("version");
    check(until > now() && actions.contains(a), 403, "操作未获准或变更窗口已过期");
    String keys =
        switch (a) {
          case "UPGRADE" -> "version";
          case "ADD_BE", "REMOVE_BE", "ADD_OBSERVER", "REMOVE_OBSERVER" -> "address";
          case "CREATE_USER", "DROP_USER" -> "user";
          case "CREATE_ROLE", "DROP_ROLE" -> "role";
          case "ASSIGN", "UNASSIGN" -> "user role";
          case "GRANT", "REVOKE" -> "privilege table user role";
          default -> throw fail(400, "不支持的操作");
        };
    valid(b.only("site action " + keys).equals(b));
    String title = site + " · " + actionName(a) + " · ";
    check(reg.b("enabled") && seed.equals(reg.s("seed")), 409, "请先接入匹配的集群");
    try (var c = open()) {
      var nodes = topology(c);
      J base = j("engine", engine, "version", version, "members", members(nodes));
      if (auth(a)) {
        check(
            !query(c, "SHOW DATABASES").stream().noneMatch(row -> row.containsValue(database)),
            422,
            "未找到授权数据库");
        var grants = new FleetGrants(this, b);
        return grants.plan(c, title, base);
      }
      check(docker != null, 403, "此目标只开放授权");
      var slots =
          nodes.stream()
              .map(n -> docker.slot(n.s("ip")))
              .sorted(Comparator.reverseOrder())
              .toList();
      for (int i : slots) docker.owned(i, version);
      base.with("slots", slots);
      if (a.equals("UPGRADE")) {
        check(
            versions.contains(v)
                && Integer.parseInt(v.substring(4)) > Integer.parseInt(version.substring(4)),
            422,
            "只允许升至已批准的更高补丁版本");
        docker.image(10, v);
        docker.image(21, v);
        check(
            query(c, "show proc '/statistic'").stream()
                .allMatch(
                    r ->
                        r.n("unhealthytabletnum") == 0
                            && r.n("inconsistenttabletnum") == 0
                            && r.n("cloningtabletnum") == 0),
            409,
            "仍有分片异常或迁移未完成");
        check(
            query(c, "show processlist").stream()
                .noneMatch(
                    r ->
                        !in(r.s("command"), "Sleep", "Daemon")
                            && !r.s("info").toLowerCase(Locale.ROOT).contains("show processlist")),
            409,
            "存在活动会话，请先停写并排空查询");
        check(
            query(c, "show load from " + ident(database)).stream()
                .allMatch(r -> in(r.s("state"), "FINISHED", "CANCELLED")),
            409,
            "存在运行中导入");
        return plan(
            title + version + " → " + v,
            base,
            "维护停机，执行前须停止外部写入",
            "保留旧容器和卷，离线复制全部数据",
            "按原地址启动新版本，逐节点校验版本与引擎 ID");
      }
      boolean be = a.endsWith("_BE"), add = a.startsWith("ADD_");
      valid(in(a, "ADD_BE", "ADD_OBSERVER", "REMOVE_BE", "REMOVE_OBSERVER"));
      int i = docker.slot(b.s("address"));
      valid(be ? i > 20 : i > 10 && i < 20);
      long count = slots.stream().filter(k -> be ? k > 20 : k > 10 && k < 20).count();
      check(add ? !slots.contains(i) : slots.contains(i), 409, "节点已存在或目标不在集群");
      if (add) {
        check(
            count < Integer.parseInt(p.getProperty(be ? "maxBE" : "maxObserver", "0")),
            422,
            "超过节点配额");
        docker.unused(i, "0");
      } else if (be) {
        check(
            count > Math.max(1, Integer.parseInt(p.getProperty("minBE", "1"))),
            422,
            "不可低于后端节点保留数量");
        var storage = nodes.stream().filter(n -> n.containsKey("backendid")).toList();
        for (J tbl :
            query(
                c,
                "select table_name from information_schema.tables where table_schema='"
                    + database
                    + "' and table_type='BASE TABLE'")) {
          for (J part :
              query(
                  c, "show partitions from " + ident(database) + "." + ident(tbl.s("table_name"))))
            check(part.n("replicationnum") < count, 422, "副本数量超过缩容后的节点数");
        }
        long need = 0, free = 0;
        for (J n : storage) {
          if (n.s("ip").equals(b.s("address")))
            need = Objects.requireNonNull(bytes(n.s("datausedcapacity")));
          else free += Objects.requireNonNull(bytes(n.s("availcapacity")));
        }
        check(free > need * 1.25, 422, "剩余节点容量不足或未取得容量");
      }
      return plan(
          title + b.s("address"),
          base,
          add ? "创建独立卷与节点，注册至集群" : be ? "由引擎检查副本约束并执行安全退役，等待副本迁移完成" : "注销只读观察节点",
          "核对成员与健康状态" + (add ? "" : "，停机留存数据卷"));
    } catch (SQLException e) {
      throw fail(422, "引擎预检失败，请核对连接、权限和对象 · " + e.getErrorCode());
    }
  }

  static J plan(String title, J base, String... steps) {
    return j("summary", title, "before", base, "steps", List.of(steps));
  }

  interface Probe {
    boolean test() throws Exception;
  }

  void await(Probe probe, int seconds) throws Exception {
    long end = now() + seconds * 1000L;
    do {
      try {
        if (probe.test()) return;
      } catch (SQLException | Fault ignored) {
      }
      Thread.sleep(2000);
    } while (now() < end);
    throw fail(504, "未在时限内确认结果，请查看节点日志并复核");
  }

  void apply(J b, J base, String job, Consumer<String> log) throws Exception {
    String a = b.s("action"), v = b.s("version");
    if (auth(a)) {
      try (var c = open()) {
        new FleetGrants(this, b).apply(c, job, log);
      }
      return;
    }
    check(!a.equals("INSTALL"), 422, "该操作已下线");
    if (a.equals("UPGRADE")) {
      docker.upgrade(
          base.strings("slots").stream().map(Integer::parseInt).toList(),
          base.s("version"),
          v,
          job,
          log);
    } else {
      int i = docker.slot(b.s("address"));
      boolean be = i > 20, add = a.startsWith("ADD_");
      String op =
          be
              ? (add ? "ADD BACKEND" : "DECOMMISSION BACKEND")
              : (add ? "ADD OBSERVER" : "DROP OBSERVER");
      log.accept(actionName(a) + " · " + docker.ip(i));
      try (var c = open()) {
        if (be && add) docker.start(i, base.s("version"), job, true);
        query(c, "ALTER SYSTEM " + op + " \"" + docker.ip(i) + (be ? ":9050" : ":9010") + "\"");
        if (!be && add) docker.start(i, base.s("version"), job, true);
      }
      if (!add) {
        await(
            () -> {
              try (var c = open()) {
                return query(c, be ? "SHOW BACKENDS" : "SHOW FRONTENDS").stream()
                    .noneMatch(n -> n.s("ip").equals(docker.ip(i)));
              }
            },
            600);
        log.accept("引擎已移除成员，保留原容器和卷");
        docker.retire(i, job);
      }
    }
    log.accept("等待全部节点在线并核对版本");
    await(() -> complete(b, base), 180);
  }

  boolean complete(J b, J base) {
    try (var c = open()) {
      var nodes = topology(c);
      String a = b.s("action");
      if (!engine.equals(base.s("engine")) || !reg.b("enabled") || !reg.s("seed").equals(seed))
        return false;
      if (auth(a)) return new FleetGrants(this, b).verified(c);
      if (docker == null) return false;
      if (!version.equals(b.s("version", base.s("version")))) return false;
      List<String> actual = members(nodes);
      List<String> expected = new ArrayList<>(base.strings("members"));
      if (a.startsWith("REMOVE_")) {
        expected.removeIf(m -> m.startsWith(b.s("address") + "|"));
        if (!docker
            .run(
                "ps", "-aq", "--filter", "name=^/" + docker.node(docker.slot(b.s("address"))) + "$")
            .isEmpty()) return false;
      }
      if (a.startsWith("ADD_")) {
        actual = actual.stream().filter(m -> !m.startsWith(b.s("address") + "|")).toList();
        if (nodes.size() != actual.size() + 1) return false;
      }
      if (!actual.equals(expected)) return false;
      for (J n : nodes) docker.owned(docker.slot(n.s("ip")), version);
      return !query(c, "select 1").isEmpty();
    } catch (Exception e) {
      return false;
    }
  }
}

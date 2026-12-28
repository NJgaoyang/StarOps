package com.starops;

import static com.starops.J.*;
import static com.starops.StarRocks3322Adapter.*;

import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.stereotype.Component;

@Component
class Sources {
  static final String DOC = "monitor.sources.v1";
  static final String DISCOVERY = "monitor.discovery.v1";
  final Db db;
  final WebMonitor web;
  final Cluster cluster;

  Sources(Db db, WebMonitor web, Cluster cluster) {
    this.db = db;
    this.web = web;
    this.cluster = cluster;
  }

  J saved(String c) {
    J body = db.doc(c, DOC);
    return body.isEmpty() ? j() : web.unseal("sources/" + c, body);
  }

  static String endpoint(J n) {
    return n.s("kind").toLowerCase(Locale.ROOT) + "." + n.s("host");
  }

  static void apply(Properties p, J data) {
    for (String k : Discovery.TABLES) if (!data.s(k).isBlank()) p.setProperty(k, data.s(k));
    for (J n : data.list("nodes")) {
      // A page override must never redirect an existing HTTP Basic credential.
      if (n.s("kind").equals("FE") && !n.s("address").equals(p.getProperty(endpoint(n))))
        p.setProperty("anonymous." + endpoint(n), "true");
      p.setProperty("override." + endpoint(n), "true");
      if (n.s("address").isEmpty()) p.remove(endpoint(n));
      else p.setProperty(endpoint(n), n.s("address"));
    }
    for (J row : data.list("hosts"))
      p.setProperty("machine." + row.s("host"), "SSH " + row.s("address"));
  }

  List<J> inventory(String c) {
    return db.rows(
        "select node_kind kind,host_name host,http_port port,http_port httpPort,query_port"
            + " queryPort,service_port servicePort,engine_id engineId,id from sr_node where"
            + " cluster_id=? and retired_at is null order by host,kind",
        c);
  }

  J form(String c, J cluster, Properties props, J data) {
    apply(props, data);
    List<J> nodes = inventory(c);
    NodeRoutes.resolve(nodes, Cluster.seeds(cluster), props, false);
    for (J n : nodes) {
      String reported = n.s("host") + ":" + n.s("port");
      String suggested =
          props instanceof WebMonitor.Account a
                  && Settings.validSeed(reported)
                  && !a.mappedHosts.contains(endpoint(n))
                  && !props.containsKey("override." + endpoint(n))
              ? reported
              : "";
      n.with("address", props.getProperty(endpoint(n), suggested));
    }
    List<J> hosts = new ArrayList<>();
    for (String host : nodes.stream().map(n -> n.s("host")).distinct().toList()) {
      J prior =
          data.list("hosts").stream()
              .filter(r -> r.s("host").equals(host))
              .findFirst()
              .orElse(null);
      hosts.add(
          prior == null
              ? j("host", host, "address", host + ":22", "mode", "OFF", "configured", false)
              : prior
                  .only("host address mode user fingerprint auditEnabled auditDir")
                  .with("configured", true));
    }
    J detected = db.doc(c, DISCOVERY);
    List<J> checks = detected.isEmpty() ? new ArrayList<>() : Discovery.summary(detected);
    if (!checks.isEmpty())
      describeChecks(checks, nodes, db.doc(c, "collection.routes").obj("logs").size());
    J result =
        j(
            "expectedVersion",
            cluster.n("version"),
            "hosts",
            hosts,
            "nodes",
            nodes,
            "detected",
            checks);
    for (String k : Discovery.TABLES) result.with(k, data.s(k));
    return result;
  }

  static J credential(J row, List<J> old) {
    J item = row.only("host address user mode fingerprint secret");
    check(
        Settings.validSeed(row.s("address")) && row.s("user").matches("[a-zA-Z0-9._-]{1,64}"),
        422,
        "请核对 SSH 地址、端口和账号");
    check(row.s("fingerprint").matches("SHA256:[a-zA-Z0-9+/]{43}=?"), 422, "请核对 SSH 主机指纹");
    if (row.s("secret").isEmpty()) {
      String keys = "host address user mode fingerprint";
      J saved =
          old.stream().filter(r -> r.only(keys).equals(row.only(keys))).findFirst().orElse(null);
      check(saved != null, 422, "新建或修改 SSH 目标后请重新填写密码或私钥");
      item.with("secret", saved.s("secret"));
    }
    return item;
  }

  J draft(String c, J b, J old) {
    J data = j();
    for (String k : Discovery.TABLES) {
      String value = b.s(k).strip();
      if (!value.isEmpty()) {
        check(value.matches("[\\p{L}0-9_-]{1,128}\\.[\\p{L}0-9_-]{1,128}"), 422, "表名请填写为 库名.表名");
        data.with(k, value);
      }
    }
    Set<String> hosts = new HashSet<>(),
        keys = new HashSet<>(),
        fes = new HashSet<>(),
        auditPaths = new HashSet<>();
    for (J n : inventory(c)) {
      hosts.add(n.s("host"));
      if (n.s("kind").equals("FE")) fes.add(n.s("host"));
      keys.add(endpoint(n));
    }
    List<J> logins = new ArrayList<>(), nodes = new ArrayList<>();
    for (J n : b.list("nodes")) {
      version(keys.remove(endpoint(n)));
      check(n.s("address").isBlank() || Settings.validSeed(n.s("address")), 422, "请填写有效的指标地址和端口");
      nodes.add(n.only("kind host address"));
    }
    for (J row : b.list("hosts")) {
      version(hosts.remove(row.s("host")));
      check(
          !row.b("auditEnabled") || (fes.contains(row.s("host")) && !row.s("mode").equals("OFF")),
          422,
          "仅已配置 SSH 的 FE 可启用审计日志");
      if (!row.s("mode").equals("OFF")) {
        J item = credential(row, old.list("hosts"));
        if (row.b("auditEnabled")) {
          String dir = SshAudit.directory(row.s("auditDir"));
          check(
              auditPaths.add(row.s("address").toLowerCase(Locale.ROOT) + "/" + dir),
              422,
              "多个 FE 共用 SSH 地址时请分别填写不同的日志目录");
          item.with("auditEnabled", true, "auditDir", dir);
        }
        logins.add(item);
      }
    }
    version(keys.isEmpty() && hosts.isEmpty());
    Map<String, J> accounts = new HashMap<>();
    for (J row : logins) {
      J identity = row.only("mode user fingerprint secret");
      J previous = accounts.putIfAbsent(row.s("address"), identity);
      check(previous == null || previous.equals(identity), 422, "同一 SSH 地址请使用相同的账号、指纹和凭据");
    }
    return data.with("nodes", nodes, "hosts", logins);
  }

  Object handle(Request x, String op) {
    x.require("ADMIN");
    String c = x.c;
    J cl = cluster.get(c);
    check(!web.cfg.mock() && cl.b("hasMonitor"), 422, "请先连接真实集群");
    if (op.equals("postSourcesFingerprint")) {
      check(inventory(c).stream().anyMatch(n -> n.s("host").equals(x.b.s("host"))), 409, "集群节点已变化");
      return j("fingerprint", SshMetrics.fingerprint(web.cfg, x.b));
    }
    String ref =
        db.need(
                "select provider_ref ref from secret_binding where cluster_id=? and"
                    + " purpose='MONITOR' and enabled=1 order by rotated_at desc limit 1",
                c)
            .s("ref");
    Properties p = web.read(c, ref);
    J old = saved(c);
    if (op.equals("getSources")) return form(c, cl, p, old);
    version(cl.n("version") == x.b.n("expectedVersion"));
    J data = draft(c, x.b, old);
    apply(p, data);
    if (op.equals("postSourcesCheck")) return test(cl, p, data);
    valid(op.equals("putSources"));
    version(
        db.run(
                "update sr_cluster set config_version=config_version+1,updated_at=now(3) where"
                    + " enabled=1 and id=? and config_version=?",
                c,
                cl.n("version"))
            == 1);
    db.save(c, DOC, web.seal("sources/" + c, data));
    db.run(
        "delete from platform_document where cluster_id=? and doc_key in"
            + " ('monitor.discovery.v1','machines')",
        c);
    x.detail.with("sshHosts", data.list("hosts").size());
    return x.receipt();
  }

  static void describeChecks(List<J> checks, List<J> nodes, long logs) {
    long count = nodes.stream().filter(n -> n.s("kind").equals("FE")).count();
    for (J check : checks) {
      if (!check.s("status").equals("NOT_CONFIGURED")) continue;
      switch (check.s("name")) {
        case "SQL 审计表" -> {
          if (logs > 0)
            check.with(
                "name",
                "SQL 审计",
                "status",
                logs == count ? "PASS" : "PARTIAL",
                "note",
                "已匹配 " + logs + " / " + count + " 个 FE 的审计日志");
          else check.with("note", "未发现审计表或日志，短查询可能遗漏");
        }
        case "耗时分布表" -> {
          check.with(
              "name",
              "查询耗时",
              "status",
              "OPTIONAL",
              "note",
              count == 1 ? "自动汇总 SQL 审计，无样本时使用单 FE 直报" : "自动汇总 SQL 审计，缺少审计时显示各 FE 指标和最大值");
        }
        case "写入请求表" -> check.with("note", "仅统计客户端写入请求时需要，不影响导入任务采集");
      }
    }
  }

  static J httpCheck(WebMonitor web, J n, String address) {
    J result = j("name", n.s("kind") + " 指标 · " + n.s("host"));
    if (address.isBlank()) return result.with("status", "NOT_CONFIGURED", "note", "未设置指标地址");
    try {
      String text = web.sr.fetch(WebMonitor.destination(address, web.cfg, false), "/metrics", null);
      if (!NodeRoutes.validBody(text, n.s("kind")))
        return result.with("status", "FAILED", "note", "指标类型不符，请核对 " + address);
      return result.with("status", "PASS", "note", address + " · 指标可读");
    } catch (Exception e) {
      return result.with("status", "FAILED", "note", address + " 不可达，请核对主机、端口映射和网络");
    }
  }

  J test(J cl, Properties p, J data) {
    List<J> checks = new ArrayList<>();
    boolean connected = false;
    for (String seed : Cluster.seeds(cl)) {
      try (Connection conn = web.sr.connect(seed, p, 6000, true)) {
        valid(!query(conn, "SHOW FRONTENDS").isEmpty());
        query(conn, "SHOW BACKENDS");
        checks.add(j("name", "数据库 " + seed, "status", "PASS", "note", "连接正常"));
        if (!connected) {
          checks.addAll(Discovery.summary(Discovery.inspect(conn, p)));
          connected = true;
        }
      } catch (Exception e) {
        checks.add(j("name", "数据库 " + seed, "status", "FAILED", "note", "请检查入口网络、账号与节点权限"));
      }
    }
    var nodes = inventory(cl.s("id"));
    NodeRoutes.resolve(nodes, Cluster.seeds(cl), p, true);
    J routes = db.doc(cl.s("id"), "collection.routes");
    J local = routes.containsKey("localLogs") ? routes.obj("localLogs") : routes.obj("logs");
    var auditChecks =
        parallel(
            data.list("hosts").stream().filter(h -> h.b("auditEnabled")).toList(),
            h -> {
              String name = "SSH 审计 · " + h.s("host");
              if (nodes.stream()
                  .anyMatch(n -> n.s("host").equals(h.s("host")) && local.containsKey(n.s("id"))))
                return j("name", name, "status", "OPTIONAL", "note", "已使用本地审计日志，跳过 SSH 采集");
              try {
                String path = SshAudit.read(web.cfg, h, null, "", "");
                return j("name", name, "status", "PASS", "note", "可读取 " + path);
              } catch (Exception e) {
                return j("name", name, "status", "FAILED", "note", sshNote(e));
              }
            });
    describeChecks(
        checks,
        nodes,
        local.size() + auditChecks.stream().filter(r -> r.s("status").equals("PASS")).count());
    checks.addAll(auditChecks);
    checks.addAll(parallel(data.list("nodes"), n -> httpCheck(web, n, n.s("address"))));
    if (nodes.stream().anyMatch(n -> "LOCAL".equals(p.getProperty("machine." + n.s("host"))))) {
      try {
        HostMetrics.local();
        checks.add(j("name", "本机指标", "status", "PASS", "note", "可以直接读取 CPU 和内存"));
      } catch (Exception e) {
        checks.add(j("name", "本机指标", "status", "FAILED", "note", "请检查 /proc 读取权限"));
      }
    }
    checks.addAll(
        parallel(
            data.list("hosts"),
            n -> {
              String name = "SSH 主机 · " + n.s("host");
              try {
                SshMetrics.sample(web.cfg, n);
                return j("name", name, "status", "PASS", "note", "可读取 CPU 与内存");
              } catch (Exception e) {
                return j("name", name, "status", "FAILED", "note", sshNote(e));
              }
            }));
    return j("items", checks);
  }

  static String sshNote(Exception e) {
    return switch (sshCode(e)) {
      case "SSH_AUDIT_NOT_FOUND" -> "未找到 fe.audit.log，请填写 FE 主机上的日志目录";
      case "SSH_AUDIT_MULTIPLE" -> "找到多个日志目录，请指定当前 FE 的目录";
      case "SSH_AUDIT_DENIED" -> "请检查目录和日志读取权限，填写真实路径，避免符号链接";
      case "SSH_SFTP" -> "无法打开 SFTP，请检查 SSH 服务是否允许文件读取";
      case "SSH_AUDIT_READ" -> "读取审计日志失败，请检查 SFTP 连接和目录权限";
      case "SSH_HOST_KEY" -> "指纹不匹配，请与主机管理员核实";
      case "SSH_LOGIN" -> "认证失败，请检查账号、密码或私钥";
      case "SSH_CONNECT" -> "无法连接，请检查 SSH 地址和端口";
      default -> "请核对密钥格式和 Linux 主机 /proc 读取权限";
    };
  }

  static String sshCode(Exception e) {
    return e instanceof Fault && e.getMessage().startsWith("SSH_") ? e.getMessage() : "SSH_READ";
  }

  static <T> List<T> parallel(List<J> items, java.util.function.Function<J, T> task) {
    if (items.isEmpty()) return List.of();
    try (var pool =
        Executors.newFixedThreadPool(Math.min(6, items.size()), Thread.ofVirtual().factory())) {
      return items.stream()
          .map(n -> CompletableFuture.supplyAsync(() -> task.apply(n), pool))
          .toList()
          .stream()
          .map(CompletableFuture::join)
          .toList();
    }
  }

  J inspect(String c, Connection conn, Properties p, long version) {
    J result = db.doc(c, DISCOVERY);
    if (result.n("version") != version || now() - result.n("at") >= 300000L) {
      result = Discovery.inspect(conn, p).with("version", version);
      db.save(c, DISCOVERY, result);
    }
    for (String key : Discovery.TABLES) {
      if (result.containsKey(key)) p.setProperty(key, result.s(key));
      else p.remove(key);
    }
    if (result.containsKey("auditFields")) {
      Map<String, String> columns = new HashMap<>();
      result.obj("auditFields").forEach((key, col) -> columns.put(key, col.toString()));
      p.setProperty(
          "auditProjection",
          Discovery.auditSelect(
              columns, Boolean.parseBoolean(p.getProperty("verifiedReferences"))));
    }
    return result;
  }
}

package com.starops;

import static com.starops.J.*;
import static com.starops.StarRocks3322Adapter.*;

import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.*;
import java.time.*;
import java.util.*;
import javax.crypto.Cipher;
import org.springframework.stereotype.Component;

/**
 * Monitor credentials supplied by an administrator are scoped to that cluster and its exact FE
 * endpoints.
 */
@Component
final class WebMonitor {
  static final String REF = "@web";
  static final String DOC = "monitor.connection.v1";
  @org.springframework.beans.factory.annotation.Autowired AuditReader auditReader;
  final Db db;
  final Settings cfg;
  final StarRocks3322Adapter sr;

  WebMonitor(Db db, Settings cfg, StarRocks3322Adapter sr) {
    this.db = db;
    this.cfg = cfg;
    this.sr = sr;
  }

  static final class Account extends Properties {
    final List<String> seeds;
    final String clusterId;
    final Set<String> mapped = new HashSet<>(), mappedHosts = new HashSet<>();

    Account(List<String> seeds, J login, String zone) {
      this.seeds = List.copyOf(seeds);
      this.clusterId = login.s("clusterId");
      setProperty("user", login.s("username"));
      setProperty("password", login.s("password"));
      setProperty("tls", String.valueOf(login.b("tls")));
      setProperty("zone", zone);
    }

    @Override
    public String toString() {
      return "StarRocks monitor";
    }
  }

  /** Resolve the destination before connecting. Local-only targets need explicit site approval. */
  static String destination(String address, Settings cfg, boolean tls) {
    check(Settings.validSeed(address), 422, "请填写有效的主机名或 IPv4 地址和端口");
    String host = address.split(":")[0];
    try {
      InetAddress[] resolved = InetAddress.getAllByName(host);
      String chosen = null;
      for (InetAddress ip : resolved) {
        check(
            !ip.isAnyLocalAddress()
                && !ip.isLinkLocalAddress()
                && !ip.isMulticastAddress()
                && (!ip.isLoopbackAddress() || cfg.allowed(address))
                && !ip.getHostAddress().equals("100.100.100.200")
                && !ip.getHostAddress().equals("255.255.255.255"),
            422,
            "该地址是本机或保留地址，请使用数据库服务地址");
        if (ip instanceof Inet4Address && chosen == null) chosen = ip.getHostAddress();
      }
      if (tls) return address;
      check(chosen != null, 422, "未找到可用的 IPv4 地址");
      return chosen + address.substring(address.indexOf(':'));
    } catch (UnknownHostException e) {
      throw fail(422, "无法解析主机 " + host + "，请检查域名或使用可达的 IP 地址");
    }
  }

  record Verified(Account account, List<J> nodes, String clusterId, J saved) {}

  Verified verify(List<String> seeds, J login, String zone) {
    return verify(seeds, login, zone, null);
  }

  private Verified verify(List<String> seeds, J login, String zone, List<J> checks) {
    check(!cfg.mock(), 422, "模拟模式不支持连接真实数据库");
    check(
        !seeds.isEmpty() && seeds.size() <= 16 && new HashSet<>(seeds).size() == seeds.size(),
        422,
        "请填写 1 到 16 个不同的 FE 入口");
    check(!login.s("username").isBlank() && login.containsKey("password"), 422, "请填写数据库账号和密码");
    Account account = new Account(seeds, login, zone);
    List<J> nodes = new ArrayList<>();
    String identity = "";
    for (String seed : seeds) {
      try (Connection conn = sr.connect(seed, account, 6000, true)) {
        var fes = query(conn, "SHOW FRONTENDS");
        check(
            !fes.isEmpty() && !fes.getFirst().s("clusterid").isBlank(),
            422,
            "无法读取 StarRocks 集群标识，请检查账号的节点查看权限");
        String observed = fes.getFirst().s("clusterid");
        if (identity.isBlank()) {
          identity = observed;
          if (checks != null) checks.addAll(Discovery.summary(Discovery.inspect(conn, account)));
          for (J n : fes) nodes.add(node(n, true, BEIJING));
          for (J n : query(conn, "SHOW BACKENDS")) nodes.add(node(n, false, BEIJING));
        }
        check(identity.equals(observed), 422, "多个 FE 入口属于不同的集群，请检查地址");
      } catch (SQLException e) {
        if (e.getErrorCode() == 1045 || "28000".equals(e.getSQLState()))
          throw fail(422, "数据库认证失败，请核对账号、密码和来源主机授权");
        if (in("" + e.getErrorCode(), "1142", "1227", "5203"))
          throw fail(422, "账号无权查看节点，请授予读取 FE 和 BE 拓扑所需的权限");
        throw fail(422, "无法读取 " + seed + " 的集群信息，请检查网络、查询端口、加密选项和账号权限");
      }
    }
    if (!login.s("clusterId").isEmpty())
      check(identity.equals(login.s("clusterId")), 409, "集群标识已变化，请重新测试连接");
    var entries = login.list("endpoints");
    Map<String, String> addresses = new HashMap<>();
    for (J entry : entries) {
      String key = entry.s("engineId");
      valid(addresses.put(key, entry.s("address").trim()) == null);
    }
    List<J> mapped = new ArrayList<>();
    long feCount = nodes.stream().filter(n -> n.s("kind").equals("FE")).count();
    for (J n : nodes) {
      String host = n.s("host");
      String jdbc = "";
      if (n.s("kind").equals("FE")) {
        jdbc =
            seeds.stream()
                .filter(seed -> seed.split(":")[0].equalsIgnoreCase(host))
                .findFirst()
                .orElse(feCount == 1 ? seeds.getFirst() : "");
      }
      String advertised = host + ":" + n.s("httpPort");
      String addr = addresses.remove(n.s("engineId"));
      if (addr == null)
        addr =
            login.containsKey("endpoints") ? "" : Settings.validSeed(advertised) ? advertised : "";
      check(addr.isBlank() || Settings.validSeed(addr), 422, "指标地址应为主机名或 IPv4 地址加端口");
      n.with(
          "endpoint",
          addr,
          "state",
          n.b("alive") ? "ONLINE" : "OFFLINE",
          "build",
          n.s("engineVersion"));
      mapped.add(
          j(
              "host",
              host,
              "kind",
              n.s("kind"),
              "address",
              addr,
              "jdbc",
              jdbc,
              "engineId",
              n.s("engineId")));
    }
    check(addresses.isEmpty(), 409, "节点已变化，请重新测试连接");
    for (J r : mapped)
      if (!r.s("address").isBlank()) account.setProperty(Sources.endpoint(r), r.s("address"));
    if (!login.containsKey("endpoints")) {
      J routes = NodeRoutes.resolve(nodes, seeds, account, checks != null);
      if (feCount == 1) {
        J fe = nodes.stream().filter(n -> n.s("kind").equals("FE")).findFirst().orElseThrow();
        String key = Sources.endpoint(fe);
        String external = seeds.getFirst().split(":")[0] + ":" + fe.s("httpPort");
        if (!routes.obj(key).b("docker") && Settings.validSeed(external))
          account.setProperty(key, external);
      }
      for (J item : mapped) item.with("address", account.getProperty(Sources.endpoint(item), ""));
      for (J n : nodes) n.with("endpoint", account.getProperty(Sources.endpoint(n), ""));
    }
    return new Verified(
        account,
        nodes,
        identity,
        login
            .only("username password tls")
            .with("seeds", seeds, "zone", zone, "clusterId", identity, "nodes", mapped));
  }

  J login(String c, J body, List<String> addresses) {
    if (!body.b("reuseConnection")) return body.obj("connection");
    valid(!c.isBlank() && !body.containsKey("connection"));
    J old = unseal(c, db.doc(c, DOC));
    check(addresses.equals(old.strings("seeds")), 422, "修改 FE 地址需重新填写数据库账号和密码");
    return old.only("username password tls clusterId");
  }

  J preview(List<String> seeds, J login, String zone, String existing, long sshPort) {
    List<J> checks = new ArrayList<>();
    Verified v = verify(seeds, login, zone, checks);
    if (!existing.isEmpty()) {
      J prior = unseal(existing, db.doc(existing, DOC));
      check(prior.s("clusterId").equals(v.clusterId()), 409, "此入口属于其他集群，请使用新增集群");
      J overrides = db.doc(existing, Sources.DOC);
      Map<String, String> custom = new HashMap<>();
      if (!overrides.isEmpty())
        for (J n : unseal("sources/" + existing, overrides).list("nodes"))
          custom.put(Sources.endpoint(n), n.s("address"));
      Map<String, J> previous = new HashMap<>();
      for (J row : prior.list("nodes")) previous.put(row.s("engineId"), row);
      for (J node : v.nodes()) {
        J row = previous.get(node.s("engineId"));
        if (row != null && row.s("host").equals(node.s("host"))) {
          String reported = node.s("host") + ":" + node.s("httpPort");
          String saved = row.s("address");
          node.with(
              "endpoint",
              custom.getOrDefault(
                  Sources.endpoint(node),
                  saved.equalsIgnoreCase(reported) ? node.s("endpoint") : saved));
        }
      }
    }
    long logCount =
        v.nodes().stream()
            .filter(n -> n.s("kind").equals("FE") && auditReader.find("", n, seeds) != null)
            .count();
    if (!existing.isBlank())
      logCount = Math.max(logCount, db.doc(existing, "collection.routes").obj("logs").size());
    Sources.describeChecks(checks, v.nodes(), logCount);
    checks.addAll(Sources.parallel(v.nodes(), n -> Sources.httpCheck(this, n, n.s("endpoint"))));
    return j(
        "sshHosts",
        sshPort > 0 ? HostAccess.discover(cfg, v, sshPort) : null,
        "ready",
        true,
        "identity",
        v.clusterId(),
        "nodes",
        v.nodes(),
        "items",
        java.util.stream.Stream.concat(
                java.util.stream.Stream.of(
                    j("name", "数据库入口", "status", "PASS", "note", seeds.size() + " 个入口连接成功"),
                    j("name", "节点发现", "status", "PASS", "note", v.nodes().size() + " 个节点")),
                checks.stream())
            .toList());
  }

  private static final String ENCRYPTED_DOCS =
      " from platform_document where doc_key in (?, 'monitor.sources.v1') or (doc_key='ding' and"
          + " json_contains_path(body,'one','$.robot.ciphertext'))";

  // Check the key against the saved data before the first poll. No connections or messages.
  void verifyStoredCredentials() {
    for (J row : db.rows("select cluster_id cid, doc_key kind, body" + ENCRYPTED_DOCS, DOC)) {
      String c = row.s("cid");
      J body = row.obj("body");
      try {
        if (DOC.equals(row.s("kind"))) unseal(c, body);
        else if (Sources.DOC.equals(row.s("kind"))) unseal("sources/" + c, body);
        else unseal("ding/" + c, body.obj("robot"));
      } catch (Fault e) {
        throw fail(503, "无法解密集群 " + c + " 的已有配置，请恢复与元数据库配套的 conf/.monitor-key");
      }
    }
  }

  synchronized Properties key(boolean create) throws Exception {
    Path root = Path.of(cfg.secretDir()), file = root.resolve(".monitor-key");
    if (Files.isSymbolicLink(root) || ((int) Files.getAttribute(root, "unix:mode") & 077) != 0)
      throw new java.io.IOException();
    if (create && Files.notExists(file)) {
      if (db != null && db.count("select count(*)" + ENCRYPTED_DOCS, DOC) != 0)
        throw new java.io.IOException("已有加密配置，不能重新生成密钥");
      byte[] bytes = new byte[32];
      RNG.nextBytes(bytes);
      Path tmp =
          Files.createTempFile(
              root,
              ".monitor-",
              ".tmp",
              PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
      try {
        Files.write(tmp, bytes);
        Files.createLink(file, tmp);
      } finally {
        Files.deleteIfExists(tmp);
      }
    }
    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
        || ((int) Files.getAttribute(file, "unix:mode") & 077) != 0
        || Files.size(file) != 32) throw new java.io.IOException();
    Properties key = new Properties();
    key.setProperty("keyBase64", Base64.getEncoder().encodeToString(Files.readAllBytes(file)));
    return key;
  }

  J seal(String c, J saved) {
    try {
      byte[] iv = new byte[12];
      RNG.nextBytes(iv);
      byte[] ciphertext =
          SqlArchive.crypt(
              key(true),
              DOC + "/" + c,
              iv,
              json(saved).getBytes(StandardCharsets.UTF_8),
              Cipher.ENCRYPT_MODE);
      return j(
          "iv",
          Base64.getEncoder().encodeToString(iv),
          "ciphertext",
          Base64.getEncoder().encodeToString(ciphertext));
    } catch (Exception e) {
      throw fail(503, "无法安全保存监控凭据，请检查平台密钥目录和权限");
    }
  }

  J unseal(String c, J data) {
    try {
      byte[] plain =
          SqlArchive.crypt(
              key(false),
              DOC + "/" + c,
              Base64.getDecoder().decode(data.s("iv")),
              Base64.getDecoder().decode(data.s("ciphertext")),
              Cipher.DECRYPT_MODE);
      return parse(new String(plain, StandardCharsets.UTF_8));
    } catch (Exception e) {
      throw fail(503, "监控凭据不可用，请检查平台密钥或重新配置连接");
    }
  }

  void bind(String c, Verified verified) {
    J overrides = db.doc(c, Sources.DOC);
    if (!overrides.isEmpty())
      db.save(
          c,
          Sources.DOC,
          seal("sources/" + c, unseal("sources/" + c, overrides).with("nodes", List.of())));
    J prior = db.doc(c, DOC);
    if (!prior.isEmpty())
      check(unseal(c, prior).s("clusterId").equals(verified.clusterId()), 409, "此入口属于其他集群，请使用新增集群");
    for (J row :
        db.rows(
            "select engine_id engineId from sr_node where cluster_id=? and node_kind='FE' and"
                + " retired_at is null",
            c))
      check(row.s("engineId").startsWith(verified.clusterId() + ":"), 409, "目标集群与现有节点不一致，已保留原连接");
    db.save(
        c,
        "health",
        db.doc(c, "health").with("status", "CONNECTING", "connectingUntil", now() + 30000));
    db.save(c, DOC, seal(c, verified.saved()).with("tls", verified.saved().b("tls")));
    db.run(
        "update secret_binding set enabled=0 where cluster_id=? and purpose='MONITOR' and"
            + " binding_name<>'monitor'",
        c);
    db.run(
        "insert into secret_binding values(null,?,'MONITOR','monitor',?,1,1,now(3)) on duplicate"
            + " key update provider_ref=?,version_no=version_no+1,enabled=1,rotated_at=now(3)",
        c,
        REF,
        REF);
  }

  Properties read(String c, String ref) {
    if (!REF.equals(ref)) return cfg.secret(ref);
    J saved = unseal(c, db.doc(c, DOC));
    Account account = new Account(saved.strings("seeds"), saved, saved.s("zone"));
    for (J row : saved.list("nodes")) {
      String host = row.s("host");
      account.mapped.add(row.s("engineId"));
      account.mappedHosts.add(Sources.endpoint(row));
      if (!row.s("jdbc").isBlank()) account.setProperty("jdbc." + host, row.s("jdbc"));
      if (!row.s("address").isBlank())
        account.setProperty(row.s("kind").toLowerCase(Locale.ROOT) + "." + host, row.s("address"));
    }
    return account;
  }
}

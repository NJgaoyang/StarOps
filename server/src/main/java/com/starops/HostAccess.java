package com.starops;

import static com.starops.J.*;

import java.util.*;

/** 同一集群共用一组 SSH 凭据。仅对管理员核对过地址和指纹的本次发现节点生效。 */
final class HostAccess {
  static Map<String, String> addresses(WebMonitor.Verified verified, long port) {
    var addresses = new LinkedHashMap<String, String>();
    var account = verified.account();
    NodeRoutes.resolve(verified.nodes(), account.seeds, account, false);
    for (J n : verified.nodes()) {
      String host = n.s("host"), address = host;
      if ("LOCAL".equals(account.getProperty("machine." + host))
          && NodeRoutes.localIp(host).isEmpty()) {
        address =
            account.seeds.stream()
                .map(s -> NodeRoutes.localIp(s.split(":")[0]))
                .filter(s -> !s.isEmpty())
                .findFirst()
                .orElse(host);
      }
      addresses.put(host, address + ":" + port);
    }
    return addresses;
  }

  static List<J> discover(Settings cfg, WebMonitor.Verified verified, long port) {
    var addresses = addresses(verified, port);
    var probes =
        Sources.parallel(
            addresses.values().stream().distinct().map(a -> j("address", a)).toList(),
            row -> {
              try {
                return row.with("fingerprint", SshMetrics.fingerprint(cfg, row));
              } catch (Fault ex) {
                return row.with("fingerprint", "");
              }
            });
    var keys = new HashMap<String, String>();
    for (J probe : probes) {
      check(!probe.s("fingerprint").isBlank(), 422, probe.s("address") + " 无法读取 SSH 指纹，请检查主机和端口");
      keys.put(probe.s("address"), probe.s("fingerprint"));
    }
    return addresses.entrySet().stream()
        .map(
            e ->
                j(
                    "host",
                    e.getKey(),
                    "address",
                    e.getValue(),
                    "fingerprint",
                    keys.get(e.getValue())))
        .toList();
  }

  static List<J> prepare(WebMonitor.Verified verified, J body, List<J> prior) {
    J ssh = body.obj("hostAccess");
    String dir =
        SshAudit.directory(body.s("auditDir").strip().replaceFirst("(?<=/)fe[.]audit[.]log$", ""));
    Set<String> fes = new HashSet<>(), seen = new HashSet<>();
    for (J node : verified.nodes()) if (node.s("kind").equals("FE")) fes.add(node.s("host"));
    List<J> hosts = new ArrayList<>();
    if (ssh.isEmpty()) {
      for (J row : prior) hosts.add(row.copy());
    } else {
      var expected = addresses(verified, ssh.n("port"));
      for (J target : ssh.list("targets")) {
        check(target.s("address").equals(expected.remove(target.s("host"))), 409, "主机列表已变化，请重新检测");
        hosts.add(Sources.credential(target.copy().merge(ssh.only("mode user secret")), List.of()));
      }
      check(expected.isEmpty(), 409, "主机列表已变化，请重新检测");
    }
    for (J host : hosts)
      if (fes.remove(host.s("host"))) {
        check(
            seen.add(host.s("address").toLowerCase(Locale.ROOT)),
            422,
            "多个 FE 共用同一地址，请在高级设置中分别指定日志目录");
        host.with("auditEnabled", true, "auditDir", dir);
      }
    check(fes.isEmpty(), 422, "请填写 FE 主机 SSH 账号和密码");
    return hosts;
  }

  static void configure(WebMonitor web, String c, WebMonitor.Verified verified, J body) {
    if (!body.containsKey("hostAccess") && !body.containsKey("auditDir")) return;
    J encrypted = web.db.doc(c, Sources.DOC);
    J sources = encrypted.isEmpty() ? j() : web.unseal("sources/" + c, encrypted);
    List<J> hosts = prepare(verified, body, sources.list("hosts"));
    var checks = new LinkedHashMap<String, J>();
    for (J row : hosts) {
      if (row.b("auditEnabled")) checks.put(row.s("address"), row);
      else if (body.containsKey("hostAccess")) checks.putIfAbsent(row.s("address"), row);
    }
    var failures =
        Sources.parallel(
            List.copyOf(checks.values()),
            row -> {
              try {
                if (body.containsKey("hostAccess")) SshMetrics.sample(web.cfg, row);
                if (row.b("auditEnabled")) SshAudit.read(web.cfg, row, null, "", "");
                return "";
              } catch (Exception ex) {
                return row.s("address") + " · " + Sources.sshNote(ex);
              }
            });
    for (String reason : failures) check(reason.isEmpty(), 422, reason);
    web.db.save(c, Sources.DOC, web.seal("sources/" + c, sources.with("hosts", hosts)));
    web.db.run("delete from platform_document where cluster_id=? and doc_key='machines'", c);
  }
}

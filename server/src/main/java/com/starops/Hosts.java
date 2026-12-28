package com.starops;

import static com.starops.J.*;

import com.jcraft.jsch.*;
import java.io.*;
import java.time.*;
import java.util.*;
import java.util.stream.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
class Hosts {
  @Autowired Db db;
  @Autowired Monitor monitor;
  @Autowired Settings cfg;
  @Autowired Optional<Simulation> sim;

  J info(String c, J n) {
    J r =
        db.one(
            "select t.node_id nodeId,t.ssh_host host,t.ssh_port port,t.ssh_user user,t.auth_mode"
                + " authMode,t.host_key_sha256 fingerprint,t.service_template"
                + " template,t.install_dir installDir,t.timeout_sec timeoutSec,t.version_no"
                + " version,if(t.enabled,t.test_state,'STALE') testState,t.tested_at"
                + " testedAt,b.binding_name credentialAlias from ssh_target t join secret_binding b"
                + " on b.id=t.secret_id where t.cluster_id=? and t.node_id=?",
            c,
            n.s("id"));
    if (r != null) return r;
    return j(
        "nodeId",
        n.s("id"),
        "host",
        n.s("host"),
        "port",
        22,
        "user",
        "starrocks",
        "authMode",
        "KEY",
        "fingerprint",
        "",
        "template",
        "SR_" + n.s("kind"),
        "installDir",
        "/opt/starrocks",
        "timeoutSec",
        5,
        "version",
        0,
        "testState",
        "UNCONFIGURED");
  }

  J binding(String c, J n, J b) {
    check(
        n.s("approvalState").equals("APPROVED")
            && n.s("host").equals(b.s("host"))
            && b.s("template").equals("SR_" + n.s("kind"))
            && b.s("installDir").equals("/opt/starrocks")
            && b.s("hostKeySha256").matches("SHA256:[a-zA-Z0-9+/]{43}=?")
            && b.s("user").matches("[a-z_][a-z0-9_-]{0,31}")
            && !b.s("user").equals("root"),
        422,
        "未批准的资产、路径、指纹或服务身份");
    J binding =
        db.need(
            "select provider_ref ref,version_no ver from secret_binding where cluster_id=? and id=?"
                + " and purpose='SSH' and enabled=1",
            c,
            b.s("secretId"));
    version(info(c, n).n("version") == b.n("version"));
    return binding;
  }

  Session connect(J draft, J binding) throws Exception {
    Properties p = cfg.secret(binding.s("ref"));
    String host = draft.s("host");
    check(
        (host + ":" + draft.s("port")).equals(p.getProperty("address"))
            && draft.s("user").equals(p.getProperty("user"))
            && draft.s("hostKeySha256").equals(p.getProperty("fingerprint")),
        422,
        "服务端指纹或目标不一致");
    JSch ssh = new JSch();
    if (draft.s("authMode").equals("KEY"))
      ssh.addIdentity(
          "approved", Base64.getDecoder().decode(p.getProperty("privateKeyBase64")), null, null);
    Session s = ssh.getSession(draft.s("user"), host, (int) draft.n("port"));
    verifyHost(s, draft.s("hostKeySha256"), null);
    if (draft.s("authMode").equals("PASSWORD")) s.setPassword(p.getProperty("password"));
    s.setTimeout((int) draft.n("timeoutSec") * 1000);
    s.connect(s.getTimeout());
    return s;
  }

  static void verifyHost(Session s, String expected, java.util.function.Consumer<String> observer) {
    s.setHostKeyRepository(
        new HostKeyRepository() {
          public int check(String name, byte[] key) {
            try {
              String fingerprint =
                  "SHA256:"
                      + Base64.getEncoder()
                          .withoutPadding()
                          .encodeToString(
                              java.security.MessageDigest.getInstance("SHA-256").digest(key));
              if (observer != null) observer.accept(fingerprint);
              return fingerprint.equals(expected.replace("=", "")) ? OK : CHANGED;
            } catch (Exception e) {
              return CHANGED;
            }
          }

          public void add(HostKey h, UserInfo u) {}

          public void remove(String h, String t) {}

          public void remove(String h, String t, byte[] k) {}

          public String getKnownHostsRepositoryID() {
            return "approved";
          }

          public HostKey[] getHostKey() {
            return new HostKey[0];
          }

          public HostKey[] getHostKey(String h, String t) {
            return getHostKey();
          }
        });
    s.setConfig("StrictHostKeyChecking", "yes");
  }

  J test(Request x, J n) {
    J b = x.b, binding = binding(x.c, n, b);
    version(info(x.c, n).n("version") == b.n("version"));
    try {
      if (cfg.mock()) valid(b.s("hostKeySha256").equals(n.s("fingerprint")));
      else connect(b, binding).disconnect();
    } catch (Exception e) {
      return j(
          "nodeId",
          n.s("id"),
          "verdict",
          "BLOCK",
          "checks",
          List.of(Operations.checkRow("SSH", false, "", "指纹、凭据或连接验证失败")));
    }
    String ticket = token();
    long expires = now() + 120000;
    db.run(
        "insert into ssh_test_ticket values(?,?,?,?,?,?,?,?,now(3),?,null)",
        hash(ticket),
        x.c,
        x.uid(),
        n.s("id"),
        hash(json(new TreeMap<>(b))),
        n.n("version"),
        binding.n("ver"),
        b.s("hostKeySha256"),
        ts(expires));
    return j(
        "nodeId",
        n.s("id"),
        "verdict",
        "PASS",
        "ticket",
        ticket,
        "expiresAt",
        iso(expires),
        "checks",
        List.of(Operations.checkRow("SSH", true, "主机公钥及身份已验证", "")));
  }

  J save(Request x, J item, String id) {
    J b = item.obj("draft");
    byte[] t = hash(item.s("ticket"));
    check(
        !db.need("select task_id task from cluster_guard where cluster_id=? for update", x.c)
            .containsKey("task"),
        409,
        "维护期间禁止更新 SSH 配置");
    J ticket =
        db.need(
            "select node_id nid from ssh_test_ticket where token_hash=? and actor_id=? and"
                + " cluster_id=? for update",
            t,
            x.uid(),
            x.c);
    if (!id.isEmpty()) valid(id.equals(ticket.s("nid")));
    J n = monitor.node(x.c, ticket.s("nid"));
    J secret = binding(x.c, n, b);
    version(info(x.c, n).n("version") == b.n("version"));
    version(
        db.run(
                "update ssh_test_ticket set consumed_at=now(3) where token_hash=? and draft_hash=?"
                    + " and node_version=? and secret_version=? and consumed_at is null and"
                    + " expires_at>now(3)",
                t,
                hash(json(new TreeMap<>(b))),
                n.n("version"),
                secret.n("ver"))
            == 1);
    db.run("delete from ssh_target where node_id=?", n.s("id"));
    db.run(
        "insert into ssh_target values(null,?,?,?,?,?,?,?,?,?,?,?,'VERIFIED',now(3),1,?)",
        x.c,
        n.s("id"),
        b.s("host"),
        b.n("port"),
        b.s("user"),
        b.s("authMode"),
        b.s("secretId"),
        b.s("hostKeySha256"),
        b.s("template"),
        b.s("installDir"),
        b.n("timeoutSec"),
        b.n("version") + 1);
    return info(x.c, n);
  }

  List<J> logs(String c, J n, String source) {
    return logs(c, n, source, false, j());
  }

  List<J> logs(String c, J n, String source, boolean head, J meta) {
    valid(in(source, "INFO", "WARN", "fe.log", "be.INFO", "fe.warn.log", "be.WARNING"));
    if (cfg.mock()) return sim.orElseThrow().logs(c, n.s("id"));
    J conf = info(c, n);
    check(conf.s("testState").equals("VERIFIED"), 422, "需先绑定已验证的 SSH 只读凭据");
    J row =
        db.need(
            "select secret_id secretId from ssh_target where cluster_id=? and node_id=?",
            c,
            n.s("id"));
    J b = conf.with("secretId", row.s("secretId"), "hostKeySha256", conf.s("fingerprint"));
    J bind = binding(c, n, b);
    Session s = null;
    try {
      s = connect(b, bind);
      ChannelSftp channel = (ChannelSftp) s.openChannel("sftp");
      channel.connect(5000);
      boolean fe = n.s("kind").equals("FE"), warn = source.toLowerCase().contains("warn");
      String path =
          "/opt/starrocks/"
              + (fe
                  ? "fe/log/" + (warn ? "fe.warn.log" : "fe.log")
                  : "be/log/" + (warn ? "be.WARNING" : "be.INFO"));
      return readLog(channel, path, head, meta);
    } catch (Exception e) {
      throw fail(422, "无法验证日志路径、指纹或读取权限");
    } finally {
      if (s != null) s.disconnect();
    }
  }

  static List<J> readLog(ChannelSftp channel, String path) throws Exception {
    return readLog(channel, path, false, j());
  }

  static List<J> readLog(ChannelSftp channel, String path, boolean head, J meta) throws Exception {
    check(
        Set.of(
                "/opt/starrocks/fe/log/fe.log",
                "/opt/starrocks/fe/log/fe.warn.log",
                "/opt/starrocks/be/log/be.INFO",
                "/opt/starrocks/be/log/be.WARNING")
            .contains(path),
        422,
        "日志路径未批准");
    check(
        channel.realpath(path).equals(path)
            && !channel.lstat(path).isLink()
            && channel.stat(path).isReg(),
        422,
        "拒绝路径跳转");
    long size = channel.stat(path).getSize();
    try (var stream = channel.get(path, null, head ? 0 : Math.max(0, size - 262144))) {
      byte[] buffer = stream.readNBytes(262144);
      meta.with("usedBytes", buffer.length, "total", size, "status", size > 262144 ? "已截断" : "完整");
      String data = new String(buffer, java.nio.charset.StandardCharsets.UTF_8);
      check(
          channel.realpath(path).equals(path)
              && !channel.lstat(path).isLink()
              && channel.stat(path).getSize() >= size,
          422,
          "文件已变更，请刷新");
      if (head && size > 262144) data = data.substring(0, Math.max(0, data.lastIndexOf(10)));
      return Arrays.stream(data.split("\\R"))
          .skip(!head && size > 262144 ? 1 : 0)
          .filter(l -> l.matches("^(\\d{4}-\\d{2}-\\d{2}|[IWEF]\\d{4}).*"))
          .map(
              l ->
                  j(
                      "level",
                      l.contains("ERROR") || l.startsWith("E")
                          ? "ERROR"
                          : l.contains("WARN") || l.startsWith("W") ? "WARN" : "INFO",
                      "message",
                      safe(l)))
          .toList();
    }
  }

  Object handle(Request x, String op) {
    J b = x.b;
    if (op.equals("postSshBatch")) {
      var items = b.list("items");
      valid(items.stream().map(a -> a.obj("draft").s("template")).distinct().count() == 1);
      return items.stream().map(i -> save(x, i, "")).toList();
    }
    J n = monitor.node(x.c, x.id);
    return switch (op) {
      case "getNodesNidSsh" -> info(x.c, n);
      case "putNodesNidSsh" -> save(x, b, x.id);
      case "postNodesNidSshTest" -> test(x, n);
      case "postNodesNidApprove" -> {
        version(
            n.n("version") == b.n("expectedVersion")
                && n.s("engineId").equals(b.s("expectedEngineId")));
        if (!cfg.mock()) {
          Properties p = cfg.secret(b.s("evidenceRef"));
          check(
              n.s("host").equals(p.getProperty("host"))
                  && n.s("engineId").equals(p.getProperty("engineId"))
                  && x.c.equals(p.getProperty("cluster"))
                  && n.s("engineVersion").equals(p.getProperty("build")),
              422,
              "审批凭证不匹配");
        }
        version(
            db.run(
                    "update sr_node set"
                        + " approval_state='APPROVED',approval_ref=?,version_no=version_no+1 where"
                        + " id=? and version_no=?",
                    b.s("evidenceRef"),
                    x.id,
                    n.n("version"))
                == 1);
        yield monitor.node(x.c, x.id);
      }
      case "getNodesNidLogs" -> {
        String k = x.p.s("keyword").toLowerCase();
        J page =
            x.page(
                logs(x.c, n, x.p.s("source")).stream()
                    .filter(r -> x.eq(r, "level") && r.s("message").toLowerCase().contains(k))
                    .toList());
        yield page.with("rotationDetected", false, "truncated", !cfg.mock());
      }
      case "postNodesNidLogsExport" -> {
        String key = b.s("snapshot");
        var snap = x.checked(key);
        var rows = snap.rows();
        J filters = b.copy();
        filters.remove("snapshot");
        valid(snap.filter().equals(x.path.replace("/export", "") + hex(new TreeMap<>(filters))));
        yield Api.csv(rows);
      }
      default -> throw fail(404, "无此操作");
    };
  }
}

package com.starops;

import static com.starops.J.*;

import com.jcraft.jsch.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * The deployment owns the pinned, forced-command guard. SSH input is a typed request, never a shell
 * expression.
 */
@Component
class ServiceControl {
  static final J policy = resource("/starrocks-3.3.22.json").obj("operations");
  static final String command = "/usr/local/libexec/starops-guard --stdio-v1";
  @Autowired Settings cfg;
  @Autowired Hosts hosts;
  @Autowired Db db;

  static String stopMechanism(String kind, List<String> argv, J evidence, boolean drain) {
    if (!drain
        || !in(kind, "FE", "BE")
        || !policy.obj("mappings").strings("STOP_" + kind).equals(argv)) return "BLOCK";
    for (String flag : policy.strings("requiredEvidence"))
      if (!Boolean.TRUE.equals(evidence.get(flag))) return "BLOCK";
    return policy.obj("stopMechanism").s(kind);
  }

  static String timeout(boolean sent) {
    return policy.s(sent ? "afterDispatchTimeout" : "beforeDispatchTimeout");
  }

  J permit(String c, J n) {
    check(cfg.execution() && !cfg.mock(), 422, "未批准真实执行");
    check(
        n.s("approvalState").equals("APPROVED")
            && n.s("engineVersion").matches("3[.]3[.]22[-+][A-Za-z0-9.-]+")
            && in(n.s("kind"), "FE", "BE"),
        422,
        "构建或部署未通过审批");
    J target = hosts.info(c, n);
    check(
        target.s("testState").equals("VERIFIED")
            && target.s("template").equals("SR_" + n.s("kind")),
        422,
        "缺少主机核验");
    String alias = "control_" + c + "_" + n.s("id");
    Properties p = cfg.secret(alias);
    check(
        p.getProperty("build", "").equals(n.s("engineVersion"))
            && n.s("engineId").equals(p.getProperty("engineId"))
            && n.s("host").equals(p.getProperty("host"))
            && target.s("fingerprint").equals(p.getProperty("fingerprint"))
            && "INSTALL_GUARD_V1".equals(p.getProperty("service"))
            && "true".equals(p.getProperty("authorized")),
        422,
        "执行批准与资产不符");
    String user = p.getProperty("user", "");
    valid(user.matches("[a-z_][a-z0-9_-]{0,31}") && !in(user, "root", target.s("user")));
    String start = p.getProperty("startSha256", ""), stop = p.getProperty("stopSha256", "");
    valid(start.matches("[0-9a-f]{64}") && stop.matches("[0-9a-f]{64}"));
    return j(
        "alias",
        alias,
        "user",
        user,
        "host",
        n.s("host"),
        "hostKeySha256",
        p.getProperty("fingerprint"),
        "authMode",
        "KEY",
        "port",
        target.n("port"),
        "timeoutSec",
        Math.min(20, target.n("timeoutSec")),
        "node",
        n.only("id kind role engineVersion engineId host servicePort"),
        "service",
        "INSTALL_GUARD_V1",
        "startSha256",
        start,
        "stopSha256",
        stop);
  }

  // A short-lived, independently generated approval, backed by the site inventory and drain
  // controller.
  J evidence(String c, J params, List<J> nodes) {
    check(cfg.execution() && !cfg.mock() && !params.s("scope").equals("WORKLOAD"), 422, "未批准执行");
    Properties p = cfg.secret("evidence_" + c);
    J e = parse(p.getProperty("evidence", "{}"));
    check(
        e.s("cluster").equals(c)
            && e.n("expiresMs") > now()
            && e.n("observedMs") <= now() + 2000
            && e.n("observedMs") > now() - 30000,
        422,
        "现场核验已过期");
    check(
        e.strings("actions").contains(params.s("action"))
            && e.strings("nodes").equals(nodes.stream().map(n -> n.s("id")).toList()),
        422,
        "变更范围与审批不匹配");
    for (String flag :
        List.of(
            "mounts",
            "identity",
            "noAutoRestart",
            "remoteFencing",
            "scriptVerified",
            "metadataCurrent",
            "completeReplicaMap",
            "trafficControl",
            "capacity",
            "backup",
            "independentManagement",
            "healthyVoters",
            "journal",
            "offlineInventory",
            "topologyPolicyPassed")) check(e.b(flag), 422, "未核验 " + flag);
    String approval = e.s("approvalId");
    valid(!e.s("topologyRevision").isBlank() && !e.s("drainRevision").isBlank());
    valid(approval.matches("[A-Za-z0-9_-]{1,96}"));
    return j(
        "replicaMap",
        e.obj("replicaMap"),
        "approvalId",
        approval,
        "topologyRevision",
        e.s("topologyRevision"),
        "digest",
        hex(nodes.stream().map(n -> permit(c, n)).toList()),
        "drain",
        e.s("drainRevision"));
  }

  boolean approved(String c, J cl, J params, List<J> nodes) {
    if (!cfg.execution() || !cl.s("deployment").equals("LINUX") || nodes.isEmpty()) return false;
    try {
      return !evidence(c, params, nodes).isEmpty();
    } catch (Exception e) {
      return false;
    }
  }

  J invoke(J permit, J request) throws Exception {
    Session session = hosts.connect(permit, j("ref", permit.s("alias")));
    try {
      if (request.s("phase").equals("DRAIN")) session.setTimeout(130000);
      ChannelExec channel = (ChannelExec) session.openChannel("exec");
      channel.setPty(false);
      channel.setCommand(command);
      channel.setInputStream(
          new ByteArrayInputStream((json(request) + "\n").getBytes(StandardCharsets.UTF_8)));
      InputStream stdout = channel.getInputStream();
      channel.connect(3000);
      long until =
          request.s("phase").equals("DRAIN")
              ? request.n("deadlineMs")
              : now() + permit.n("timeoutSec") * 1000;
      ByteArrayOutputStream output = new ByteArrayOutputStream();
      while (!channel.isClosed() || stdout.available() > 0) {
        if (now() > until) throw new TimeoutException();
        if (stdout.available() == 0) {
          Thread.sleep(40);
          continue;
        }
        output.write(stdout.readNBytes(Math.min(stdout.available(), 4096)));
        valid(output.size() <= 32768);
      }
      valid(channel.getExitStatus() == 0);
      return parse(output.toString(StandardCharsets.UTF_8));
    } finally {
      session.disconnect();
    }
  }

  static boolean verify(J request, J response) {
    String phase = request.s("phase");
    J node = request.obj("node");
    if (!request.s("dispatchKey").equals(response.s("dispatchKey"))
        || request.n("epoch") != response.n("epoch")
        || !node.s("engineId").equals(response.s("engineId"))
        || !response.b("identityMatches")
        || !response.b("fenced")
        || !response.b("mounts")
        || response.n("observedMs") < request.n("issuedMs") - 1000
        || Math.abs(now() - response.n("observedMs")) > 30000) return false;
    return switch (phase) {
      case "DRAIN" ->
          response.b("trafficBlocked")
              && response.b("drainConfirmed")
              && response.b("allSourcesCovered");
      case "STOP" ->
          response.b("stopped")
              && response.b("portsClosed")
              && response.b("pidVerified")
              && response.b("drainConfirmed")
              && response.b("noEscalation")
              && response.b("topologyPolicyPassed");
      case "START" ->
          response.b("started")
              && response.b("originalData")
              && response.b("pidVerified")
              && response.b("generationVerified");
      case "VERIFY" ->
          response.b("alive")
              && response.b("generationVerified")
              && response.b("businessProbe")
              && response.b("heartbeat")
              && response.b("replicas")
              && response.b("journal")
              && response.b("uniqueLeader");
      case "NOOP" -> response.b("alreadyAtTarget");
      default -> false;
    };
  }
}

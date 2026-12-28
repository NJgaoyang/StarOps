package com.starops;

import static com.starops.J.*;

import java.time.*;
import java.util.*;
import java.util.stream.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Real dispatch is isolated from the in-memory simulator. Never retry an ambiguous acknowledgement.
 */
@Component
class RemoteWorker {
  @Autowired Settings cfg;
  @Autowired Operations ops;
  @Autowired Db db;
  @Autowired ServiceControl control;
  @Autowired WorkloadControl engine;
  final String owner = UUID.randomUUID().toString();

  @Scheduled(fixedDelay = 1000)
  void tick() {
    if (cfg.cli() || cfg.mock() || !cfg.execution()) return;
    for (J row :
        db.rows(
            "select cluster_id c,id from op_task where state_code in"
                + " ('QUEUED','RUNNING','PAUSING','CANCELLING') and next_due<=now(3) and"
                + " (lease_until is null or lease_until<now(3)) order by next_due limit 2")) {
      String c = row.s("c"), id = row.s("id");
      J dispatch = db.atomic(() -> claim(c, id));
      if (dispatch == null) continue;
      J request = dispatch.obj("request"), result;
      try {
        result =
            request.b("engine")
                ? engine.invoke(dispatch.obj("permit"), request)
                : control.invoke(dispatch.obj("permit"), request);
      } catch (Exception e) {
        result = j();
      }
      J ack = result;
      db.atomic(
          () -> {
            J g = ops.guard(c);
            if (!g.s("tid").equals(id) || g.n("epoch") != request.n("epoch")) return null;
            J t = db.need(Operations.taskCols + " and t.id=? for update", c, id);
            if (db.count(
                    "select count(*) from op_task where id=? and epoch_no=? and lease_owner=? and"
                        + " lease_until>=now(3) and current_seq=? and state_code in"
                        + " ('RUNNING','PAUSING','CANCELLING')",
                    id,
                    g.n("epoch"),
                    owner,
                    request.n("seq"))
                != 1) return null;
            if (request.b("engine")) {
              if (ack.s("state").equals("WAIT") && now() - ms(t.s("startedAt")) < 900000) {
                db.run("update op_step set state_code='PLANNED' where id=?", dispatch.s("step"));
                db.run(
                    "update op_task set lease_owner=null,lease_until=null,next_due=now()+interval 3"
                        + " second where id=?",
                    id);
                return null;
              }
              if (ack.s("state").equals("FAILED")) {
                db.run(
                    "update op_step set state_code='FAILED',ended_at=now(3) where id=?",
                    dispatch.s("step"));
                ops.finish(c, t, "FAILED");
                return null;
              }
              if (!in(ack.s("state"), "VERIFIED", "ACCEPTED")) {
                freeze(c, t, dispatch.s("step"));
                return null;
              }
              db.save(c, "remote." + id, ack);
            } else if (request.s("phase").equals("DRAIN") && !ServiceControl.verify(request, ack)) {
              db.run("update op_step set state_code='PLANNED' where id=?", dispatch.s("step"));
              db.run(
                  "update op_task set"
                      + " lease_until=null,lease_owner=null,failure_code='DRAIN_TIMEOUT' where"
                      + " id=?",
                  id);
              pause(c, id, "排空未核实，未发送停止指令");
              return null;
            } else if (!ServiceControl.verify(request, ack)) {
              freeze(c, t, dispatch.s("step"));
              return null;
            }
            J receipt =
                ack.only(
                    "ref state dispatchKey epoch engineId observedMs identityMatches fenced mounts"
                        + " trafficBlocked drainConfirmed stopped started heartbeat replicas"
                        + " journal uniqueLeader");
            db.run(
                "insert into op_identity_evidence values(null,?,?,?,?,?,?,'RECEIPT',?,now(3),null)",
                c,
                id,
                dispatch.s("step"),
                g.n("epoch"),
                request.s("dispatchKey"),
                hash(json(receipt)),
                json(receipt));
            version(
                db.run(
                        "update op_step set state_code='VERIFIED',after_json=?,ended_at=now(3)"
                            + " where id=? and dispatch_key=? and epoch_no=? and"
                            + " state_code='DISPATCHING'",
                        json(receipt),
                        dispatch.s("step"),
                        request.s("dispatchKey"),
                        g.n("epoch"))
                    == 1);
            db.run(
                "update op_task set"
                    + " lease_owner=null,lease_until=null,current_seq=current_seq+1,completed_steps=completed_steps+1,next_due=now(3)+interval"
                    + " 1 second,version_no=version_no+1 where id=?",
                id);
            ops.event(
                c,
                id,
                "VERIFIED",
                (ack.s("state").equals("ACCEPTED") ? "已受理，等待引擎终态 " : "已核验受控回执 ")
                    + request.s("phase"));
            return null;
          });
    }
  }

  void freeze(String c, J t, String step) {
    db.run("update op_step set state_code='UNKNOWN',error_code='RECEIPT_UNKNOWN' where id=?", step);
    db.run(
        "update op_task set"
            + " lease_owner=null,lease_until=null,state_code='NEEDS_REVIEW',failure_code='RECEIPT_UNKNOWN',version_no=version_no+1"
            + " where id=?",
        t.s("id"));
    db.run("update cluster_guard set guard_state='REVIEW' where cluster_id=?", c);
    ops.event(c, t.s("id"), "NEEDS_REVIEW", "回执、身份或恢复证据无法确认，保留集群锁");
  }

  void pause(String c, String id, String cause) {
    db.run("update op_task set state_code='PAUSED',version_no=version_no+1 where id=?", id);
    ops.event(c, id, "PAUSED", cause);
  }

  J claim(String c, String id) {
    J guard = ops.guard(c);
    if (!guard.s("tid").equals(id)) return null;
    J t = db.need(Operations.taskCols + " and t.id=? for update", c, id), p = t.obj("params");
    if (!in(t.s("state"), "QUEUED", "RUNNING", "PAUSING", "CANCELLING")
        || guard.n("epoch") != t.n("epoch")) return null;
    J s =
        db.one(
            "select id,dispatch_key dispatchKey,node_id node,before_json info,state_code state from"
                + " op_step where task_id=? and seq_no=? order by attempt_no desc limit 1 for"
                + " update",
            id,
            t.n("seq"));
    if (s == null) {
      ops.finish(c, t, "SUCCEEDED");
      return null;
    }
    if (s.s("state").equals("DISPATCHING")) {
      if (db.count(
              "select count(*) from op_task where id=? and (lease_until is null or"
                  + " lease_until<now(3))",
              id)
          == 1) freeze(c, t, s.s("id"));
      return null;
    }
    if (!s.s("state").equals("PLANNED")) return null;
    String phase = s.obj("info").s("phase");
    if (in(phase, "SUBMIT", "DRAIN", "STOP", "NOOP")
        || phase.equals("START") && p.s("action").equals("START")) {
      if (t.s("state").equals("CANCELLING")) {
        ops.finish(c, t, t.n("completedSteps") > 0 ? "PARTIAL" : "CANCELLED");
        return null;
      }
      if (t.s("state").equals("PAUSING")) {
        pause(c, id, "已到达安全边界");
        return null;
      }
    }
    J request, permit;
    try {
      J cl = ops.cluster.get(c);
      valid(
          cl.b("opsEnabled")
              && p.n("config") == cl.n("version")
              && db.count(
                      "select count(*) from app_user where id=? and auth_version=? and enabled=1",
                      t.s("uid"),
                      p.n("authVersion"))
                  == 1);
      if (Operations.windowed(p))
        valid(
            db.count(
                    "select count(*) from maintenance_window where cluster_id=? and id=? and"
                        + " revision_no=? and actor_id=? and approval_state='APPROVED' and"
                        + " begins_at<=now() and expires_at>now(3)",
                    c,
                    p.s("maintenanceWindowId"),
                    p.n("windowRevision"),
                    t.s("uid"))
                == 1);
      J report =
          db.need(
                  "select plan_json p from op_preflight where id=? and cluster_id=?",
                  p.s("approvedPreflight", t.s("preflight")),
                  c)
              .obj("p");
      if (p.s("scope").equals("WORKLOAD")) {
        valid(in(phase, "SUBMIT", "VERIFY_RESULT"));
        permit = report.obj("authorization");
        if (phase.equals("SUBMIT")) {
          valid(
              !permit.isEmpty()
                  && permit.equals(engine.permit(c, p.s("resourceId"), p.s("action"))));
          if (p.s("action").equals("RETRY_LOAD"))
            db.save(c, "retry." + p.s("resourceId"), j("task", id));
        }
        request =
            j(
                "phase",
                phase,
                "epoch",
                guard.n("epoch"),
                "dispatchKey",
                s.s("dispatchKey"),
                "cluster",
                c,
                "seq",
                t.n("seq"),
                "task",
                id,
                "engine",
                true,
                "remoteRef",
                db.doc(c, "remote." + id).get("ref"));
      } else {
        valid(cl.s("deployment").equals("LINUX"));
        List<J> all = ops.monitor.inventory(c);
        List<J> targets =
            report.strings("targets").stream()
                .map(
                    nid ->
                        all.stream().filter(n -> n.s("id").equals(nid)).findFirst().orElseThrow())
                .toList();
        J proof = control.evidence(c, p, targets);
        valid(proof.equals(report.obj("authorization")));
        J n = targets.stream().filter(a -> a.s("id").equals(s.s("node"))).findFirst().orElseThrow();
        permit = control.permit(c, n);
        valid(in(phase, "DRAIN", "STOP", "START", "VERIFY", "NOOP"));
        if (phase.equals("STOP"))
          valid(
              db.count(
                      "select count(*) from op_step where task_id=? and node_id=? and seq_no=? and"
                          + " state_code='VERIFIED' and action_code='DRAIN' and"
                          + " ended_at>now(3)-interval 30 second and attempt_no=(select"
                          + " max(attempt_no) from op_step where task_id=? and seq_no=?)",
                      id,
                      n.s("id"),
                      t.n("seq") - 1,
                      id,
                      t.n("seq") - 1)
                  == 1);
        request =
            j(
                "phase",
                phase,
                "epoch",
                guard.n("epoch"),
                "dispatchKey",
                s.s("dispatchKey"),
                "cluster",
                c,
                "seq",
                t.n("seq"),
                "task",
                id,
                "action",
                p.s("action"),
                "scope",
                p.s("scope"),
                "node",
                permit.obj("node"),
                "approval",
                proof.only("approvalId topologyRevision digest drain"),
                "planHash",
                report.s("planHash"),
                "issuedMs",
                now(),
                "deadlineMs",
                now() + (phase.equals("DRAIN") ? p.n("drainTimeoutSec", 60) * 1000 + 5000 : 22000),
                "drainTimeoutSec",
                p.n("drainTimeoutSec", 60),
                "startSha256",
                permit.s("startSha256"),
                "stopSha256",
                permit.s("stopSha256"),
                "stopMechanism",
                s.obj("info").get("stopMechanism"));
      }
    } catch (Exception e) {
      pause(c, id, "审批、窗口、资产、授权或排空证据不足，未派发");
      return null;
    }
    version(
        db.run(
                "update op_step set state_code='DISPATCHING',started_at=now(3),command_hash=? where"
                    + " id=? and state_code='PLANNED'",
                hash(json(request)),
                s.s("id"))
            == 1);
    db.run(
        "update op_task set"
            + " state_code=if(state_code='QUEUED','RUNNING',state_code),lease_owner=?,lease_until=now(3)+interval"
            + " 150 second,started_at=coalesce(started_at,now(3)),version_no=version_no+1 where"
            + " id=?",
        owner,
        id);
    ops.event(c, id, "DISPATCHING", "已登记固定模板 " + phase + "，等待独立回执");
    return j("request", request, "permit", permit, "step", s.s("id"));
  }
}

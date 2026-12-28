package com.starops;

import static com.starops.J.*;

import java.time.*;
import java.util.*;
import java.util.stream.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
class Operations {
  @Autowired Db db;
  @Autowired Settings cfg;
  @Autowired Monitor monitor;
  @Autowired ServiceControl service;
  @Autowired WorkloadControl engine;
  @Autowired Cluster cluster;

  static final String taskCols =
      """
select t.id,t.actor_id uid,u.login_name actor,t.state_code state,t.version_no version,t.completed_steps completedSteps,t.total_steps totalSteps,
t.last_event_no lastEventNo,t.created_at createdAt,t.started_at startedAt,t.ended_at endedAt,t.task_kind action,t.params_json params,
t.failure_code failureCode,t.preflight_id preflight,t.epoch_no epoch,t.current_seq seq,t.failure_stage failureStage
from op_task t join app_user u on u.id=t.actor_id where t.cluster_id=?
""";

  static boolean voter(J n) {
    return in(n.s("role"), "FOLLOWER", "LEADER");
  }

  static boolean quorum(List<J> all, Set<String> down) {
    long total = all.stream().filter(Operations::voter).count();
    return total > 0
        && all.stream()
                .filter(Operations::voter)
                .filter(n -> n.b("alive") && !down.contains(n.s("id")))
                .count()
            >= total / 2 + 1;
  }

  static boolean tablet(int replicas, String mode, int min, Collection<String> healthy) {
    int need =
        switch (mode) {
          case "ALL" -> replicas;
          case "ONE" -> 1;
          case "MAJORITY" -> replicas / 2 + 1;
          default -> Integer.MAX_VALUE;
        };
    return replicas > 0
        && healthy != null
        && healthy.stream().distinct().count() >= Math.max(need, min);
  }

  static void permission(Request x, J b) {
    List<String> required = Auth.perms.obj("operation").strings(b.s("action") + "@" + b.s("scope"));
    valid(!required.isEmpty());
    required.forEach(x::require);
  }

  List<J> windows(Request x, String action) {
    x.require("cluster.lifecycle");
    return db
        .rows(
            "select id,revision_no revision,begins_at startsAt,expires_at endsAt,allowed_json"
                + " allowed,approval_state status from maintenance_window where cluster_id=? and"
                + " actor_id=? and approval_state='APPROVED' and begins_at<=now(3) and"
                + " expires_at>now(3)",
            x.c,
            x.uid())
        .stream()
        .map(w -> w.with("approvedActions", w.obj("allowed").strings("actions")))
        .filter(w -> w.strings("approvedActions").contains(action))
        .toList();
  }

  static boolean windowed(J b) {
    return b.s("scope").equals("CLUSTER") && in(b.s("action"), "STOP", "RESTART");
  }

  static J checkRow(String k, boolean pass, String yes, String no) {
    return j(
        "key", k, "verdict", pass ? "PASS" : "BLOCK", "evidence", j("message", pass ? yes : no));
  }

  static int order(J n) {
    return switch (n.s("role")) {
      case "OBSERVER" -> 1;
      case "FOLLOWER" -> 2;
      case "LEADER" -> 3;
      default -> 0;
    };
  }

  static void step(List<J> steps, J n, String phase) {
    steps.add(
        j(
            "seq",
            steps.size() + 1,
            "nodeId",
            n.s("id"),
            "target",
            n.s("name"),
            "action",
            phase,
            "phase",
            phase,
            "drainRequired",
            phase.equals("STOP"),
            "stopMechanism",
            phase.equals("STOP") ? n.s("kind") + "_TERM_AFTER_DRAIN" : null,
            "adapterVersion",
            "3.3.22"));
  }

  static void stop(List<J> steps, J n) {
    step(steps, n, "DRAIN");
    step(steps, n, "STOP");
  }

  static void start(List<J> steps, J n) {
    step(steps, n, "START");
    for (int i = 0; i < 3; i++) step(steps, n, "VERIFY");
  }

  J plan(Request x, J b) {
    permission(x, b);
    String c = x.c, a = b.s("action"), scope = b.s("scope");
    J cl = cluster.get(c);
    valid(!b.s("reason").isBlank() && b.s("graceful", "true").equals("true"));
    List<J> checks = new ArrayList<>(), steps = new ArrayList<>();
    List<String> ids = b.strings("nodeIds");
    boolean work = scope.equals("WORKLOAD"),
        rolling = a.equals("ROLLING_RESTART"),
        whole = scope.equals("CLUSTER") && !rolling;
    valid(
        (scope.equals("SINGLE")
                ? ids.size() == 1
                : scope.equals("BATCH") ? !ids.isEmpty() : ids.isEmpty())
            && work == b.containsKey("resourceId"));
    List<J> all = monitor.inventory(c),
        targets =
            all.stream()
                .filter(
                    n ->
                        !work
                            && (ids.isEmpty()
                                ? !in(scope, "BE", "FE") || n.s("kind").equals(scope)
                                : ids.contains(n.s("id"))))
                .sorted(Comparator.comparingInt(Operations::order))
                .toList();
    if (!ids.isEmpty()) check(targets.size() == ids.size(), 404, "目标不在当前集群");
    J enginePermit = work ? engine.approved(c, b.s("resourceId"), a) : j();
    boolean live =
        work ? !enginePermit.isEmpty() : cl.b("opsEnabled") && service.approved(c, cl, b, targets);
    J authorization = work ? enginePermit : live ? service.evidence(c, b, targets) : j();
    var replicaMap = cfg.mock() ? db.doc(c, "replicas") : authorization.obj("replicaMap");
    long windowRevision = 0;
    if (work) {
      if (a.equals("CANCEL_QUERY"))
        checks.add(checkRow("CANCEL_UNSUPPORTED", false, "", "3.3.22 查询身份存在歧义，禁止取消查询"));
      else {
        J row =
            db.need(
                "select id,object_name name,state_code state,kind,detail_masked info from workload"
                    + " where cluster_id=? and id=? and (kind='mv')=?",
                c,
                b.s("resourceId"),
                a.equals("REFRESH_MV"));
        boolean retry = a.equals("RETRY_LOAD");
        boolean ok =
            !enginePermit.isEmpty()
                || cfg.mock()
                    && (retry
                        ? row.obj("info").b("canRetry") && in(row.s("state"), "FAILED", "CANCELLED")
                        : row.obj("info").b("canRefresh") && !row.s("state").equals("RUNNING"));
        checks.add(checkRow("WORKLOAD", ok, "已核验定义及终态", "缺少已批准的重放定义、受控执行能力或可靠终态"));
        steps.add(j("seq", 1, "target", row.s("name"), "action", a, "phase", "SUBMIT"));
        steps.add(j("seq", 2, "target", row.s("name"), "action", a, "phase", "VERIFY_RESULT"));
      }
    } else {
      checks.add(
          checkRow(
              "TARGET",
              !targets.isEmpty()
                  && targets.stream().allMatch(n -> n.s("approvalState").equals("APPROVED"))
                  && (!scope.equals("BATCH") || ids.size() < all.size()),
              "目标身份已核验",
              "清单为空、未经审批或批量包含整群"));
      if (!a.equals("START") && !whole) {
        boolean votes = true, replicas = true;
        for (J target : targets) {
          Set<String> down =
              rolling || a.equals("RESTART") ? Set.of(target.s("id")) : Set.copyOf(ids);
          if (voter(target)) votes &= quorum(all, down);
          if (target.s("kind").equals("BE")) {
            List<J> tablets = replicaMap.list("tablets");
            replicas &=
                tablets.stream().anyMatch(t -> t.strings("members").contains(target.s("id")));
            Set<String> healthy =
                all.stream()
                    .filter(n -> n.b("alive") && !down.contains(n.s("id")))
                    .map(n -> n.s("id"))
                    .collect(Collectors.toSet());
            for (J t : tablets)
              if (t.strings("members").contains(target.s("id")))
                replicas &=
                    tablet(
                        (int) t.n("replicas"),
                        t.s("mode"),
                        (int) cl.obj("policy").n("minHealthyReplicas", 2),
                        t.strings("members").stream().filter(healthy::contains).toList());
          }
        }
        checks.add(checkRow("VOTERS", votes, "投票多数可维持", "投票 FE 将失去多数，Observer 不计入"));
        checks.add(checkRow("REPLICAS", replicas, "副本清单满足写入法定数", "Tablet 证据缺失或写入副本不足"));
      }
      if (windowed(b)) {
        windowRevision =
            windows(x, a).stream()
                .filter(w -> w.s("id").equals(b.s("maintenanceWindowId")))
                .mapToLong(w -> w.n("revision"))
                .findFirst()
                .orElse(0);
        checks.add(checkRow("WINDOW", windowRevision > 0, "停机窗口有效", "未选择有效维护窗口"));
      }
      if (whole) {
        var offline = db.doc(c, "priorOffline").strings("ids");
        if (!a.equals("START"))
          for (J n : targets)
            if (n.b("alive")) stop(steps, n);
            else step(steps, n, "NOOP");
        if (!a.equals("STOP")) {
          List<J> boot =
              targets.reversed().stream()
                  .filter(
                      n ->
                          a.equals("START")
                              ? !offline.contains(n.s("id")) && !n.b("alive")
                              : n.b("alive"))
                  .toList();
          if (a.equals("START")) for (J n : targets) if (!boot.contains(n)) step(steps, n, "NOOP");
          for (J n : boot) if (voter(n)) step(steps, n, "START");
          for (J n : boot)
            if (voter(n)) {
              for (int i = 0; i < 3; i++) step(steps, n, "VERIFY");
            } else start(steps, n);
        }
      } else
        for (J n : targets) {
          if (a.equals("START") && n.b("alive") || (a.equals("STOP") || rolling) && !n.b("alive")) {
            step(steps, n, "NOOP");
            continue;
          }
          if (!a.equals("START") && n.b("alive")) stop(steps, n);
          if (!a.equals("STOP")) start(steps, n);
        }
    }
    if (b.containsKey("resumeTaskId")) {
      J t = db.need(taskCols + " and t.id=?", c, b.s("resumeTaskId"));
      valid(t.s("state").equals("PAUSED") && (x.admin() || x.uid().equals(t.s("uid"))));
      J original = t.obj("params");
      for (String key : List.of("action", "scope", "resourceId", "nodeIds"))
        valid(Objects.equals(original.get(key), b.get(key)));
      List<J> remaining =
          db.rows(
              "select before_json info from op_step where task_id=? and state_code='PLANNED' order"
                  + " by seq_no",
              t.s("id"));
      steps.clear();
      // After a pause a historic DRAIN cannot authorize a new STOP.
      if (!remaining.isEmpty() && remaining.getFirst().obj("info").s("phase").equals("STOP")) {
        J prior = drainBefore(t.s("id"), t.n("seq"));
        steps.add(prior.obj("info"));
      }
      for (J entry : remaining) {
        J step = entry.obj("info");
        if (!work) valid(targets.stream().anyMatch(n -> n.s("id").equals(step.s("nodeId"))));
        steps.add(step);
      }
    }
    checks.add(
        checkRow(
            "EXECUTION",
            cl.b("opsEnabled") && (cfg.mock() || live),
            live ? "站点审批与固定模板已核验" : "仅执行合成环境操作",
            "监控只读，未核准版本、独立排空、挂载、脚本及远端互斥证据"));
    J g = db.need("select task_id task from cluster_guard where cluster_id=?", c);
    checks.add(
        checkRow("GUARD", g.s("task").equals(b.s("resumeTaskId")), "互斥状态符合预期", "已有在途或需要对账的任务"));
    String digest =
        hex(
            List.of(
                new TreeMap<>(b),
                cl.n("version"),
                x.user.n("version"),
                all.stream()
                    .map(
                        n ->
                            n.only(
                                "id engineId role host startedAt alive approvalState engineVersion"
                                    + " version"))
                    .toList(),
                steps,
                checks,
                authorization,
                windowRevision,
                replicaMap));
    return j(
        "windowRevision",
        windowRevision,
        "authorization",
        authorization,
        "planHash",
        digest,
        "verdict",
        checks.stream().anyMatch(t -> t.s("verdict").equals("BLOCK")) ? "BLOCK" : "PASS",
        "checks",
        checks,
        "steps",
        steps,
        "action",
        a,
        "scope",
        scope,
        "targets",
        work ? List.of(b.s("resourceId")) : targets.stream().map(n -> n.s("id")).toList());
  }

  J preflight(Request x) {
    J b = x.b;
    b.with("reason", safe(b.s("reason")));
    J r = plan(x, b);
    long expires = now() + 120000;
    r.with("expiresAt", iso(expires));
    b.with("reason", safe(b.s("reason")));
    db.run(
        """
insert into op_preflight(cluster_id,actor_id,action_code,input_hash,request_json,snapshot_hash,checks_json,plan_json,verdict,created_at,expires_at,auth_version,config_version,plan_hash,resume_task_id,maintenance_window_id)
values(?,?,?,?,?,?,?,?,?,now(3),?,?,?,?,?,?)
""",
        x.c,
        x.uid(),
        b.s("action"),
        hash(json(b)),
        json(b),
        hash(r.s("planHash")),
        json(r.get("checks")),
        json(r),
        r.s("verdict"),
        ts(expires),
        x.user.n("version"),
        cluster.get(x.c).n("version"),
        hash(r.s("planHash")),
        b.get("resumeTaskId"),
        b.get("maintenanceWindowId"));
    return r.with("preflightId", db.id());
  }

  J report(Request x, String id) {
    return db.need("select plan_json report from op_preflight where cluster_id=? and id=?", x.c, id)
        .obj("report")
        .with("preflightId", id);
  }

  J consume(Request x, String resume) {
    J b = x.b,
        p =
            db.need(
                "select request_json params,plan_json report,auth_version v,expires_at"
                    + " expiry,used_at used from op_preflight where id=? and actor_id=? and"
                    + " cluster_id=? for update",
                b.s("preflightId"),
                x.uid(),
                x.c);
    J r = p.obj("report"), params = p.obj("params");
    check(
        r.s("verdict").equals("PASS")
            && !p.containsKey("used")
            && ms(p.s("expiry")) > now()
            && p.n("v") == x.user.n("version")
            && params.s("resumeTaskId").equals(resume),
        422,
        "预检不可用或已过期");
    version(
        b.s("planHash").equals(r.s("planHash"))
            && plan(x, params).s("planHash").equals(r.s("planHash")));
    if (windowed(params))
      check(cluster.get(x.c).s("clusterKey").equals(b.s("confirmClusterKey")), 422, "请输入准确的集群标识");
    db.run("update op_preflight set used_at=now(3) where id=?", b.s("preflightId"));
    return params.with("windowRevision", r.n("windowRevision"));
  }

  J guard(String c) {
    return db.need(
        "select task_id tid,epoch_no epoch from cluster_guard where cluster_id=? for update", c);
  }

  J submit(Request x) {
    String c = x.c;
    J g = guard(c);
    check(!g.containsKey("tid"), 409, "集群存在未结束任务");
    check(
        db.count("select count(*) from fleet_job where cluster_id=? and locked_site is not null", c)
            == 0,
        409,
        "集群存在受控变更");
    J params = consume(x, "");
    String pid = x.b.s("preflightId");
    J r = report(x, pid);
    if (params.s("scope").equals("CLUSTER")
        && params.s("action").equals("STOP")
        && r.list("steps").stream().anyMatch(k -> k.s("phase").equals("STOP")))
      db.save(
          c,
          "priorOffline",
          j(
              "ids",
              r.list("steps").stream()
                  .filter(k -> k.s("phase").equals("NOOP"))
                  .map(k -> k.s("nodeId"))
                  .toList()));
    long epoch = g.n("epoch") + 1;
    db.run(
        """
insert into op_task(cluster_id,actor_id,preflight_id,idem_key,request_hash,task_kind,state_code,desired_state,params_json,total_steps,completed_steps,current_seq,last_event_no,epoch_no,version_no,created_at,next_due)
values(?,?,?,?,?,?,'QUEUED',?,?,?,0,1,0,?,1,now(3),now(3))
""",
        c,
        x.uid(),
        pid,
        x.key,
        hash(json(x.b)),
        params.s("action"),
        params.s("action"),
        json(
            params.with("authVersion", x.user.n("version"), "config", cluster.get(c).n("version"))),
        r.list("steps").size(),
        epoch);
    String tid = db.id();
    db.run(
        "update cluster_guard set task_id=?,epoch_no=?,guard_state='HELD',updated_at=now(3) where"
            + " cluster_id=?",
        tid,
        epoch,
        c);
    for (J s : r.list("steps"))
      db.run(
          "insert into op_step values(null,?,?,?,1,?,?,'PLANNED',?,null,?,null,?,null,null,null)",
          c,
          tid,
          s.n("seq"),
          s.get("nodeId"),
          s.s("action"),
          token(),
          json(s),
          epoch);
    event(c, tid, "QUEUED", "预检已消费，集群已锁定");
    return task(x, tid);
  }

  void event(String c, String tid, String type, String message) {
    db.run("update op_task set last_event_no=last_event_no+1 where id=?", tid);
    db.run(
        "insert into op_event select ?,id,last_event_no,null,?,?,?,now(3) from op_task where id=?",
        c,
        in(type, "NEEDS_REVIEW", "FAILED") ? "ERROR" : "INFO",
        type,
        message,
        tid);
  }

  J task(Request x, String id) {
    J t = db.need(taskCols + " and t.id=?", x.c, id), p = t.obj("params");
    String state = t.s("state");
    List<String> controls = new ArrayList<>();
    if (x.can("task.control") && (x.admin() || x.uid().equals(t.s("uid")))) {
      if (in(state, "RUNNING", "QUEUED")) controls.addAll(List.of("PAUSE", "CANCEL_REMAINING"));
      if (state.equals("PAUSED"))
        controls.addAll(
            List.of(t.containsKey("failureCode") ? "RETRY" : "RESUME", "CANCEL_REMAINING"));
      if (state.equals("NEEDS_REVIEW") && x.admin() && (cfg.mock() || cfg.execution()))
        controls.add("RECONCILE");
    }
    var steps =
        db.rows(
            "select seq_no seq,attempt_no attempt,node_id nodeId,action_code action,state_code"
                + " state,started_at startedAt,ended_at endedAt,error_code"
                + " errorCode,before_json->>'$.target' target,before_json->>'$.phase' phase from"
                + " op_step where task_id=? order by seq_no,attempt_no",
            id);
    return t.with(
        "title",
        p.s("reason"),
        "scope",
        p.s("scope"),
        "steps",
        steps,
        "allowedControls",
        controls,
        "requiresReconciliation",
        state.equals("NEEDS_REVIEW"),
        "deliveries",
        db.rows(
            Notifications.select + " and source_type='OP_RESULT' and source_key in (?,?)",
            x.c,
            id,
            id + "-review"),
        "durationMs",
        t.containsKey("startedAt")
            ? (t.containsKey("endedAt") ? ms(t.s("endedAt")) : now()) - ms(t.s("startedAt"))
            : null);
  }

  void finish(String c, J t, String state) {
    String id = t.s("id");
    db.run(
        "update op_task set state_code=?,ended_at=now(3),version_no=version_no+1 where id=?",
        state,
        id);
    if (state.equals("SUCCEEDED")
        && t.obj("params").s("scope").equals("CLUSTER")
        && t.s("action").equals("START")) db.save(c, "priorOffline", j());
    db.run("update op_step set state_code='SKIPPED' where task_id=? and state_code='PLANNED'", id);
    version(
        db.run(
                "update cluster_guard set task_id=null,guard_state='IDLE',updated_at=now(3) where"
                    + " cluster_id=? and task_id=? and epoch_no=?",
                c,
                id,
                t.n("epoch"))
            == 1);
    event(c, id, state, "任务终止状态 " + state);
    db.audit(
        c,
        j("id", t.s("uid"), "username", t.s("actor")),
        token(),
        "TASK_END",
        id,
        state,
        j("mode", cfg.mode()));
  }

  J drainBefore(String id, long seq) {
    return db.need(
        "select node_id node,attempt_no attempt,before_json info from op_step where task_id=? and"
            + " seq_no=? and action_code='DRAIN' and state_code='VERIFIED' order by attempt_no desc"
            + " limit 1",
        id,
        seq - 1);
  }

  J control(Request x) {
    J b = x.b, g = guard(x.c);
    version(g.s("tid").equals(x.id));
    J t = task(x, x.id), p = t.obj("params");
    permission(x, p);
    version(t.n("version") == b.n("version"));
    String a = b.s("action");
    check(t.strings("allowedControls").contains(a) && !b.s("reason").isBlank(), 403, "操作不适用于此任务");
    String next =
        switch (a) {
          case "PAUSE" -> "PAUSING";
          case "CANCEL_REMAINING" -> "CANCELLING";
          case "RECONCILE" -> "PAUSED";
          default -> "RUNNING";
        };
    if (a.equals("RECONCILE")) {
      check(x.admin(), 403, "仅管理员可对账");
      J unknown =
          db.need(
              "select id,node_id node,epoch_no epoch,dispatch_key dispatchKey,before_json"
                  + " info,action_code action from op_step where task_id=? and state_code='UNKNOWN'"
                  + " for update",
              x.id);
      if (!cfg.mock()) {
        check(cfg.execution() && unknown.n("epoch") == g.n("epoch"), 422, "无法核验任务代次");
        String phase = unknown.obj("info").s("phase");
        J checked;
        try {
          if (p.s("scope").equals("WORKLOAD")) {
            J permit = report(x, p.s("approvedPreflight", t.s("preflight"))).obj("authorization");
            String ref = db.doc(x.c, "remote." + x.id).s("ref");
            if (ref.isEmpty() && p.s("action").equals("RETRY_LOAD"))
              ref = "starops_" + x.c + "_" + permit.s("jobId");
            if (ref.isEmpty()) {
              Properties evidence = cfg.secret("receipt_" + x.c + "_" + x.id);
              valid(
                  evidence.getProperty("dispatchKey", "").equals(unknown.s("dispatchKey"))
                      && Long.parseLong(evidence.getProperty("epoch", "0")) == g.n("epoch"));
              ref = evidence.getProperty("queryId", "");
            }
            checked = engine.invoke(permit, j("phase", "VERIFY_RESULT", "remoteRef", ref));
            valid(checked.s("state").equals("VERIFIED"));
            db.save(x.c, "remote." + x.id, checked);
          } else {
            J n = monitor.node(x.c, unknown.s("node")), permit = service.permit(x.c, n);
            J req =
                j(
                    "phase",
                    phase,
                    "dispatchKey",
                    unknown.s("dispatchKey"),
                    "epoch",
                    g.n("epoch"),
                    "node",
                    permit.obj("node"),
                    "cluster",
                    x.c,
                    "task",
                    x.id,
                    "issuedMs",
                    now(),
                    "deadlineMs",
                    now() + 15000,
                    "reconcile",
                    true);
            checked = service.invoke(permit, req);
            valid(checked.b("reconciled") && ServiceControl.verify(req, checked));
          }
        } catch (Exception missing) {
          throw fail(422, "回执和独立状态无法相互验证，继续保留集群锁");
        }
        J receipt = checked.only("state ref epoch observedMs engineId dispatchKey reconciled");
        db.run(
            "insert into op_identity_evidence values(null,?,?,?,?,?,?,'RECONCILE',?,now(3),null)",
            x.c,
            x.id,
            unknown.s("id"),
            g.n("epoch"),
            unknown.s("dispatchKey"),
            hash(json(receipt)),
            json(receipt));
      } else {
        J n = monitor.node(x.c, unknown.s("node"));
        check(
            in(unknown.s("action"), "STOP", "START")
                && n.b("alive") == unknown.s("action").equals("START"),
            422,
            "当前状态不能证明操作已完成");
      }
      db.run(
          "update op_step set state_code='VERIFIED',ended_at=now(3) where id=?", unknown.s("id"));
      db.run(
          "update op_task set completed_steps=completed_steps+1,current_seq=current_seq+1 where"
              + " id=?",
          x.id);
      db.run("update cluster_guard set guard_state='HELD' where cluster_id=?", x.c);
    }
    if (in(a, "RESUME", "RETRY")) {
      J b2 = consume(x, x.id);
      for (String k : List.of("action", "scope", "nodeIds", "resourceId"))
        version(Objects.equals(p.get(k), b2.get(k)));
      p.with(
          "windowRevision",
          b2.n("windowRevision"),
          "approvedPreflight",
          x.b.s("preflightId"),
          "drainTimeoutSec",
          b2.n("drainTimeoutSec", 60),
          "authVersion",
          x.user.n("version"),
          "maintenanceWindowId",
          b2.get("maintenanceWindowId"),
          "config",
          cluster.get(x.c).n("version"));
      long seq = t.n("seq");
      if (db.count(
              "select count(*) from op_step where task_id=? and seq_no=? and action_code='STOP' and"
                  + " state_code='PLANNED'",
              x.id,
              seq)
          == 1) {
        var prior = drainBefore(x.id, seq);
        db.run(
            "insert into op_step"
                + " values(null,?,?,?,?,?,'DRAIN','PLANNED',?,null,?,null,?,null,null,null)",
            x.c,
            x.id,
            seq - 1,
            prior.n("attempt") + 1,
            prior.s("node"),
            token(),
            prior.s("info"),
            t.n("epoch"));
        db.run(
            "update op_task set current_seq=current_seq-1, completed_steps=completed_steps-1 where"
                + " id=?",
            x.id);
        event(x.c, x.id, "DRAIN", "恢复前重新执行排空核验");
      } else if (a.equals("RETRY") && !in(t.s("failureCode"), "LOST_ACK", "RECEIPT_UNKNOWN")) {
        var prior =
            db.one(
                "select id,node_id node,action_code action,before_json info,attempt_no attempt from"
                    + " op_step where task_id=? and seq_no=? and state_code='PLANNED' for update",
                x.id,
                t.n("seq"));
        if (prior != null) {
          db.run(
              "update op_step set state_code='FAILED',error_code=?,ended_at=now(3) where id=?",
              t.s("failureCode"),
              prior.s("id"));
          db.run(
              "insert into op_step"
                  + " values(null,?,?,?,?,?,?,'PLANNED',?,null,?,null,?,null,null,null)",
              x.c,
              x.id,
              t.n("seq"),
              prior.n("attempt") + 1,
              prior.get("node"),
              prior.s("action"),
              token(),
              prior.s("info"),
              t.n("epoch"));
        }
      }
      db.run("update op_task set params_json=?,failure_code=null where id=?", json(p), x.id);
    }
    db.run(
        "update op_task set state_code=?,version_no=version_no+1,next_due=now(3) where id=?",
        next,
        x.id);
    event(x.c, x.id, a, safe(b.s("reason")));
    return task(x, x.id);
  }

  Object handle(Request x, String op) {
    J p = x.p;
    String c = x.c, id = x.id;
    switch (op) {
      case "getMaintenanceWindows":
        return windows(x, p.s("action"));
      case "postPreflights":
        return preflight(x);
      case "postTasks":
        return submit(x);
      case "postTasksTidControl":
        return control(x);
      case "getTasks":
        return x.page(
            db.rows(taskCols + " order by t.id desc", c).stream()
                .filter(
                    r -> {
                      boolean ended = r.containsKey("endedAt");
                      return x.eq(r, "state")
                          && switch (p.s("group")) {
                            case "OPEN" -> !ended;
                            case "FAILED" ->
                                in(r.s("state"), "FAILED", "NEEDS_REVIEW", "PARTIAL")
                                    || !ended && r.containsKey("failureCode");
                            case "ENDED" -> ended;
                            default -> true;
                          };
                    })
                .map(r -> task(x, r.s("id")))
                .toList());
      case "getTasksTid":
        return task(x, id);
      case "getTasksTidReport":
        return report(x, task(x, id).s("preflight"));
      default:
        {
          task(x, id);
          long after =
              Math.max(
                  p.n("after"),
                  Long.parseLong(Objects.toString(x.http.getHeader("Last-Event-ID"), "0")));
          var events =
              db.rows(
                  "select event_no eventNo,level_code level,event_type type,happened_at"
                      + " time,message_masked message from op_event where cluster_id=? and"
                      + " task_id=? and event_no>? and event_no<=? order by event_no",
                  c,
                  id,
                  after,
                  p.n("through", Long.MAX_VALUE));
          if (op.endsWith("Logs")) return Api.csv(events);
          if (op.endsWith("Events"))
            return "retry: 1500\n\n"
                + events.stream()
                    .limit(200)
                    .map(e -> "id: " + e.s("eventNo") + "\ndata: " + json(e) + "\n\n")
                    .collect(Collectors.joining())
                + ": heartbeat\n\n";
          return x.page(events);
        }
    }
  }
}

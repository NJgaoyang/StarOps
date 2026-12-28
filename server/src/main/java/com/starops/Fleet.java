package com.starops;

import static com.starops.J.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class Fleet {
  @Autowired Db db;
  @Autowired Settings cfg;
  @Autowired PollScheduler poll;
  @Autowired StarRocks3322Adapter sr;
  final AtomicBoolean busy = new AtomicBoolean();
  volatile boolean ready;

  @org.springframework.context.event.EventListener(
      org.springframework.boot.context.event.ApplicationReadyEvent.class)
  void ready() {
    if (cfg.cli() || cfg.mock()) return;
    db.run("update fleet_job set state='REVIEW' where state='RUNNING'");
    db.run(
        "update fleet_job set state='CANCELLED' where state in ('DRAFT','QUEUED') and"
            + " spec->>'$.action'='INSTALL'");
    ready = true;
  }

  List<String> sites() {
    return Arrays.stream(System.getenv().getOrDefault("STAROPS_CHANGE_SITES", "").split(","))
        .filter(s -> !cfg.mock() && s.matches("[a-z][a-z0-9-]{1,22}"))
        .distinct()
        .toList();
  }

  J registered(String site) {
    J r =
        db.one(
            "select id,enabled,engine_cluster_id engine,config_version"
                + " version,json_unquote(json_extract(seeds_json,'$[0]')) seed from sr_cluster"
                + " where cluster_key=?",
            site);
    return r == null ? j() : r;
  }

  FleetTarget target(String site) {
    check(sites().contains(site), 403, "目标未开放变更");
    return new FleetTarget(site, cfg, sr, registered(site));
  }

  J job(String id) {
    J r =
        db.need(
            "select id,site,cluster_id clusterId,actor,state,spec,summary,steps,created,expires"
                + " from fleet_job where id=?",
            id);
    String action = r.obj("spec").s("action");
    if (action.equals("INSTALL")) {
      // Legacy entries are read-only. Never issue a confirmation token or executable plan.
      r.remove("spec");
      return r.with(
          "action",
          action,
          "summary",
          r.s("site") + " · 历史部署",
          "steps",
          List.of(),
          "events",
          List.of());
    }
    return r.with(
        "spec",
        r.obj("spec"),
        "action",
        action,
        "steps",
        parse("{\"v\":" + r.s("steps") + "}").strings("v"),
        "confirmation",
        r.s("site") + "/" + FleetTarget.actionName(action) + "/" + id,
        "events",
        db.rows("select happened,message from fleet_event where job_id=? order by id", id).stream()
            .map(e -> e.s("happened") + " " + e.s("message"))
            .toList());
  }

  void event(String id, String msg) {
    db.run("insert into fleet_event values(null,?,now(3),?)", id, msg);
  }

  J handle(Request x, String op) {
    x.require("ADMIN");
    if (!x.write) {
      var choices = new ArrayList<J>();
      for (String s : sites())
        try {
          if (registered(s).b("enabled")) {
            FleetTarget profile = target(s);
            if (!profile.actions.isEmpty()) choices.add(profile.describe());
          }
        } catch (Exception e) {
          choices.add(j("site", s, "message", "配置缺失或无效"));
        }
      return j(
          "sites",
          choices,
          "jobs",
          db
              .rows(
                  "select id from fleet_job where state<>'DRAFT' order by (locked_site is not null)"
                      + " desc,id desc limit 30")
              .stream()
              .map(a -> job(a.s("id")))
              .toList());
    }
    J b = x.b;
    String id = b.s("id");
    if (op.endsWith("Plan")) {
      FleetTarget t = target(b.s("site"));
      J plan = t.plan(b);
      db.run(
          "insert into"
              + " fleet_job(site,cluster_id,actor_id,actor,auth_version,state,spec,baseline,digest,summary,steps,created,expires)"
              + " values(?,?,?,?,?,'DRAFT',?,?,?,?,?,now(3),?)",
          t.site,
          t.reg.get("id"),
          x.uid(),
          x.user.s("username"),
          x.user.n("version"),
          json(b),
          json(plan.obj("before")),
          t.digest(plan),
          plan.s("summary"),
          json(plan.get("steps")),
          ts(Math.min(now() + 300000, t.until)));
      id = db.id();
    } else {
      valid(id.matches("[1-9][0-9]{0,17}"));
      J r = db.need("select * from fleet_job where id=? for update", id);
      J previous = job(id);
      check(b.s("confirmation").equals(previous.s("confirmation")), 422, "确认口令不匹配");
      check(!previous.s("action").equals("INSTALL"), 422, "历史部署已下线，请人工核实环境");
      FleetTarget t = target(r.s("site"));
      version(t.reg.b("enabled") && t.reg.s("id").equals(r.s("cluster_id")));
      if (op.endsWith("Execute")) {
        version(
            r.s("state").equals("DRAFT")
                && x.uid().equals(r.s("actor_id"))
                && x.user.n("version") == r.n("auth_version")
                && ms(r.s("expires")) > now());
        if (!t.reg.isEmpty()) lock(t.reg.s("id"));
        check(
            db.count("select count(*) from fleet_job where locked_site=?", t.site) == 0,
            409,
            "本环境尚有执行中或待核对任务");
        verify(t, r);
        db.run("update fleet_job set state='QUEUED' where id=?", id);
        event(id, "确认执行 · " + t.p.getProperty("ticket"));
      } else {
        version(r.s("state").equals("REVIEW"));
        if (t.complete(r.obj("spec"), r.obj("baseline"))) finish(id, t, r);
        else {
          try {
            verify(t, r);
          } catch (Exception failure) {
            throw fail(409, "无法确认目标状态或变更前状态，继续锁定");
          }
          db.run("update fleet_job set state='RESTORED' where id=?", id);
          event(id, "已核对变更前状态，解除锁定");
          audit(id, r, "RESTORED");
        }
        event(id, "人工复核 · " + x.user.s("username"));
      }
    }
    x.detail.with("jobId", id, "target", job(id).s("summary"));
    return job(id);
  }

  void lock(String cid) {
    J g =
        db.need(
            "select task_id tid,guard_state state from cluster_guard where cluster_id=? for update",
            cid);
    check(!g.containsKey("tid") && in(g.s("state"), "FREE", "IDLE"), 409, "集群存在其他任务");
  }

  void verify(FleetTarget t, J r) {
    version(t.reg.b("enabled") && t.reg.s("id").equals(r.s("cluster_id")));
    version(t.digest(t.plan(r.obj("spec"))).equals(r.s("digest")));
  }

  @Scheduled(fixedDelay = 1000)
  void tick() {
    if (!ready || !poll.ready || !busy.compareAndSet(false, true)) return;
    Thread.startVirtualThread(
        () -> {
          try {
            J r = db.one("select * from fleet_job where state='QUEUED' order by id limit 1");
            if (r != null
                && db.run(
                        "update fleet_job set state='RUNNING' where id=? and state='QUEUED'",
                        r.s("id"))
                    == 1) work(r);
          } finally {
            busy.set(false);
          }
        });
  }

  void work(J r) {
    String id = r.s("id");
    boolean started = false;
    try {
      FleetTarget t = target(r.s("site"));
      check(
          ms(r.s("expires")) > now()
              && db.count(
                      "select count(*) from app_user where id=? and auth_version=? and"
                          + " role_code='ADMIN' and enabled=1 and deleted_at is null",
                      r.s("actor_id"),
                      r.n("auth_version"))
                  == 1,
          409,
          "计划或权限已过期");
      verify(t, r);
      event(id, "复核通过，开始执行");
      started = true;
      t.apply(r.obj("spec"), r.obj("baseline"), id, msg -> event(id, msg));
      check(t.complete(r.obj("spec"), r.obj("baseline")), 409, "目标状态未确认");
      db.atomic(
          () -> {
            finish(id, t, r);
            return null;
          });
    } catch (Exception e) {
      String state = started ? "REVIEW" : "BLOCKED";
      String message =
          e instanceof Fault f
              ? f.getMessage()
              : e instanceof java.sql.SQLException q
                  ? "数据库返回 " + q.getErrorCode() + " · " + q.getSQLState()
                  : e.getClass().getSimpleName();
      db.atomic(
          () -> {
            event(id, message);
            db.run("update fleet_job set state=? where id=?", state, id);
            audit(id, r, state);
            return null;
          });
    }
  }

  void audit(String id, J r, String state) {
    db.audit(
        registered(r.s("site")).s("id"),
        j("id", r.get("actor_id"), "username", r.s("actor")),
        UUID.randomUUID().toString(),
        "fleet." + r.obj("spec").s("action"),
        "fleet/" + id,
        state,
        r.obj("spec"));
  }

  void finish(String id, FleetTarget t, J r) {
    String cid = t.reg.s("id");
    version(!cid.isEmpty() && cid.equals(r.s("cluster_id")));
    db.run("update fleet_job set state='SUCCESS',cluster_id=? where id=?", cid, id);
    db.run(
        "update sr_cluster set engine_cluster_id=?,engine_version=coalesce(engine_version,?) where"
            + " id=?",
        t.engine,
        t.version,
        cid);
    poll.due.remove(cid);
    event(id, "已回读验证 · " + t.engine + " · " + t.version);
    audit(id, r, "SUCCESS");
  }
}

package com.starops;

import static com.starops.J.*;

import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.stream.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class History {
  final Db db;
  final Settings cfg;

  History(Db db, Settings cfg) {
    this.db = db;
    this.cfg = cfg;
  }

  // Entire destination buckets are overwritten. Re-running a window never adds its previous totals.
  void aggregate(String c, int target, long begin, long until) {
    int source = target == 60 ? 0 : 60;
    long from = begin / (target * 1000L) * (target * 1000L);
    db.run(
        """
insert into metric_point(series_id,step_sec,bucket_at,value_avg,value_min,value_max,value_last,delta_sum,valid_ms,sample_count,quality,expected_ms)
select p.series_id,?,from_unixtime(floor(unix_timestamp(bucket_at)/?)*?),
sum(value_avg*valid_ms)/nullif(sum(valid_ms),0),min(value_min),max(value_max),
substring_index(group_concat(value_last order by bucket_at desc),',',1)+0,sum(delta_sum),sum(valid_ms),sum(sample_count),
case when count(value_avg)=0 then if(max(quality='RESET'),'RESET','GAP') when sum(valid_ms)<? or max(quality<>'OK') then 'PARTIAL' else 'OK' end,?
from metric_point p join metric_series s on s.id=p.series_id
where s.cluster_id=? and step_sec=? and bucket_at>=? and bucket_at<? and metric_key <> 'latency_p95_ms'
group by p.series_id,3
on duplicate key update value_avg=values(value_avg),value_min=values(value_min),value_max=values(value_max),value_last=values(value_last),
delta_sum=values(delta_sum),valid_ms=values(valid_ms),sample_count=values(sample_count),quality=values(quality),expected_ms=values(expected_ms)
""",
        target,
        target,
        target,
        target * 800,
        target * 1000,
        c,
        source,
        ts(from),
        ts(until / (target * 1000L) * (target * 1000L)));
  }

  @Scheduled(initialDelay = 18000, fixedDelay = 60000)
  void maintain() {
    if (cfg.cli()) return;
    db.run("delete from ssh_test_ticket where expires_at<now()-interval 1 day limit 5000");
    db.run("delete from sql_archive where expires_at<=now(3) limit 10000");
    for (J row : db.rows("select id,policy_json policy from sr_cluster where enabled=1")) {
      String c = row.s("id");
      J retention = row.obj("policy").obj("retention");
      long at = now();
      J checkpoint = db.doc(c, "rollup");
      long start =
          Math.max(
              at - retention.n("rawMetricHours", 48) * 3600000L, checkpoint.n("at", 0) - 3600000L);
      db.atomic(
          () -> {
            aggregate(c, 60, start, at);
            aggregate(c, 900, start, at);
            db.save(c, "rollup", j("at", at));
            return null;
          });
      try {
        db.atomic(() -> clean(c, null, false));
      } catch (RuntimeException e) {
        db.save(c, "cleanup", j("at", time(), "mode", "自动", "failed", true));
        org.slf4j.LoggerFactory.getLogger(History.class).error("集群 {} 清理失败", c, e);
      }
    }
    db.run(
        "delete from auth_session where expires_at<now(3) or revoked_at<now()-interval 1 day limit"
            + " 5000");
    db.run("delete from api_idempotency where expires_at<now(3) limit 5000");
  }

  static final long DAY = 86400000L;

  J clean(String c, J request, boolean preview) {
    J cluster =
        db.need(
            "select config_version ver,policy_json policy from sr_cluster where id=?"
                + (preview ? "" : " for update"),
            c);
    J r = Cluster.retention().merge(cluster.obj("policy").obj("retention"));
    long at = now();
    if (request == null) {
      if (!r.b("autoClean")) return j();
      J prev = db.doc(c, "cleanup");
      if (prev.containsKey("at")
          && !prev.b("pending")
          && !prev.b("failed")
          && prev.n("version") == cluster.n("ver")
          && at - ms(prev.s("at")) < 3600000L) return prev;
    } else if (!preview) {
      version(cluster.n("ver") == request.n("expectedVersion"));
      check(request.n("before") <= at && request.n("before") >= at - 300000, 409, "预览已过期，请重新预览");
      at = request.n("before");
    }
    Batch batch = new Batch(c, at, r, preview);
    for (int step : List.of(0, 60, 900)) {
      String key = step == 0 ? "rawMetricHours" : step == 60 ? "minuteDays" : "quarterHourDays";
      batch.delete(
          key,
          "metric_point",
          "series_id in (select id from metric_series where cluster_id=?) and step_sec="
              + step
              + " and bucket_at<?",
          key);
    }
    batch.delete(
        "latency", "latency_distribution", "cluster_id=? and bucket_at<?", "quarterHourDays");
    batch.delete(
        "auditLatency", "audit_latency_bucket", "cluster_id=? and bucket_at<?", "quarterHourDays");
    batch.delete("objects", "object_stat", "cluster_id=? and observed_at<?", "storageDays");
    batch.delete("storageDays", "storage_sample", "cluster_id=? and observed_at<?", "storageDays");
    batch.delete(
        "loadDays",
        "workload",
        "cluster_id=? and kind in ('load','stream') and state_code in"
            + " ('SUCCESS','FINISHED','FAILED','CANCELLED','CANCELED') and"
            + " coalesce(finished_at,last_seen)<?",
        "loadDays");
    batch.delete("io", "io_event", "cluster_id=? and event_at<?", "loadDays");
    batch.delete("editorDays", "editor_history", "cluster_id=? and happened_at<?", "editorDays");
    batch.delete("auditDays", "audit_record", "cluster_id=? and happened_at<?", "auditDays");
    batch.delete(
        "taskLogDays",
        "op_event",
        "cluster_id=? and happened_at<? and exists(select 1 from op_task t where"
            + " t.cluster_id=op_event.cluster_id and t.id=op_event.task_id and t.ended_at is not"
            + " null)",
        "taskLogDays");
    J guard =
        db.one(
            "select task_id task from cluster_guard where cluster_id=?"
                + (preview ? "" : " for update"),
            c);
    boolean blocked = guard == null || !guard.s("task").isEmpty();
    if (!blocked) {
      batch.delete(
          "profileDays",
          "profile_snapshot",
          "cluster_id=? and (captured_at<? or expires_at<=now(3))",
          "profileDays");
      batch.delete("hourly", "template_hour", "cluster_id=? and bucket_at<?", "executionDays");
      batch.delete(
          "unlinked",
          "query_event",
          "cluster_id=? and execution_id is null and observed_at<?",
          "executionDays");
      batch.delete(
          "templates",
          "sql_template",
          "cluster_id=? and last_seen<? and not exists(select 1 from query_exec q where"
              + " q.cluster_id=sql_template.cluster_id and q.template_id=sql_template.id) and not"
              + " exists(select 1 from template_hour h where h.cluster_id=sql_template.cluster_id"
              + " and h.template_id=sql_template.id)",
          "executionDays");
      batch.queries("collectorDays", "sql_class in ('COLLECTOR','INFERRED')");
      batch.queries("executionDays", "sql_class='BUSINESS'");
    }
    J result =
        j(
            "mode",
            request == null ? "自动" : "手动",
            "at",
            time(),
            "before",
            at,
            "version",
            cluster.n("ver"),
            "pending",
            batch.full || blocked,
            "blocked",
            blocked,
            "items",
            batch.items,
            "total",
            batch.total);
    return preview ? result : db.save(c, "cleanup", result);
  }

  // Preview and execution share conditions and batch limits. All children commit with their parent.
  class Batch {
    final String c;
    final long at;
    final J r;
    final boolean preview;
    final List<J> items = new ArrayList<>();
    boolean full;
    long total;

    Batch(String c, long at, J r, boolean preview) {
      this.c = c;
      this.at = at;
      this.r = r;
      this.preview = preview;
    }

    Timestamp cutoff(String key) {
      return ts(at - r.n(key) * (key.equals("rawMetricHours") ? 3600000L : DAY));
    }

    void record(String key, long n) {
      items.add(j("key", key, "count", n));
      total += n;
    }

    void delete(String key, String table, String where, String policy) {
      String source = " from " + table + " where " + where + " limit 5000";
      long n =
          preview
              ? db.count("select count(*) from (select 1" + source + ") expired", c, cutoff(policy))
              : db.run("delete" + source, c, cutoff(policy));
      record(key, n);
      full |= n == 5000;
    }

    void queries(String key, String scope) {
      List<J> ids =
          db.rows(
              "select id from query_exec q where cluster_id=? and "
                  + scope
                  + " and last_seen<? and state_code in"
                  + " ('SUCCESS','FAILED','TIMEOUT','CANCELLED','UNKNOWN','LOST_PENDING') and not"
                  + " exists(select 1 from analysis_job a where a.cluster_id=q.cluster_id and"
                  + " a.execution_id=q.id and a.job_status not in"
                  + " ('FAILED','SUCCEEDED','CANCELLED')) order by last_seen,id limit 1000"
                  + (preview ? "" : " for update"),
              c,
              cutoff(key));
      full |= ids.size() == 1000;
      record(key, ids.size());
      if (ids.isEmpty()) return;
      String list =
          ids.stream().map(row -> Long.toString(row.n("id"))).collect(Collectors.joining(","));
      long children = 0;
      for (String table :
          List.of(
              "query_node_link",
              "analysis_job",
              "profile_snapshot",
              "query_event",
              "sql_archive")) {
        String source = " from " + table + " where cluster_id=? and execution_id in (" + list + ")";
        if (preview && table.equals("profile_snapshot"))
          children +=
              db.count(
                  "select count(*)" + source + " and captured_at>=? and expires_at>now(3)",
                  c,
                  cutoff("profileDays"));
        else
          children +=
              preview ? db.count("select count(*)" + source, c) : db.run("delete" + source, c);
      }
      record(key + "Details", children);
      if (!preview)
        version(
            db.run("delete from query_exec where cluster_id=? and id in (" + list + ")", c)
                == ids.size());
    }
  }
}

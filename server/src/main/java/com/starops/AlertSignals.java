package com.starops;

import static com.starops.J.*;

import java.util.*;
import java.util.concurrent.*;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

record AlertChange(
    String cluster, String incident, String severity, String message, String outbox) {}

/** In-process wakeups only. Incidents, delivery attempts and recovery evidence live in MySQL. */
@Component
class AlertSignals {
  record Listener(String cluster, BlockingQueue<AlertChange> changes) {}

  final Set<Listener> listeners = ConcurrentHashMap.newKeySet();

  @TransactionalEventListener(fallbackExecution = true)
  void committed(AlertChange change) {
    for (Listener listener : listeners)
      if (listener.cluster().equals(change.cluster()) && !listener.changes().offer(change)) {
        listener.changes().clear();
        listener.changes().offer(change);
      }
  }

  static boolean stateRule(String k) {
    return in(k, "clusterOffline", "clusterPartial", "nodeOffline");
  }

  static boolean aggregate(String k) {
    return in(k, "clusterCpuPct", "clusterMemPct");
  }

  static boolean instant(String k) {
    return stateRule(k) || aggregate(k);
  }

  static String recovered(String key) {
    return switch (key) {
      case "clusterOffline" -> "集群恢复上线";
      case "clusterPartial" -> "集群恢复健康";
      case "nodeOffline" -> "节点恢复上线";
      default -> "指标恢复正常";
    };
  }

  static void provision(Db db, String c) {
    var titles = new LinkedHashMap<String, String>();
    titles.put("clusterCpuPct", "集群 CPU 使用率");
    titles.put("clusterMemPct", "集群内存使用率");
    titles.put("clusterOffline", "集群离线");
    titles.put("clusterPartial", "集群健康异常");
    titles.put("nodeOffline", "节点离线");
    titles.forEach(
        (key, title) -> {
          String level = in(key, "clusterOffline", "nodeOffline") ? "CRITICAL" : "WARNING";
          J r =
              j(
                  "enabled",
                  true,
                  "severity",
                  level,
                  "expressionKey",
                  key,
                  "threshold",
                  stateRule(key) ? 1 : 85,
                  "durationSec",
                  0,
                  "recoverySec",
                  0,
                  "version",
                  1);
          db.run(
              "insert into alert_rule values(null,?,?,?,?,1,?,1,0,now(3)) on duplicate key update"
                  + " id=id",
              c,
              key,
              title,
              level,
              json(r));
        });
    // Upgrade untouched factory defaults only. User-defined delays remain intact.
    db.run(
        "update alert_rule set rule_json=json_set(rule_json,'$.durationSec',0,'$.recoverySec',0)"
            + " where cluster_id=? and rule_key in ('cpuPct','memPct') and version_no=1 and"
            + " updated_by=0 and rule_json->>'$.durationSec'='30' and"
            + " rule_json->>'$.recoverySec'='60'",
        c);
  }
}

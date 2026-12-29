package com.starops;

import static com.starops.J.*;

import java.time.*;
import java.util.*;
import java.util.regex.*;
import java.util.stream.*;
import org.springframework.stereotype.Component;

@Component
class Metrics {
  static final List<String> primary =
      List.of("read_qps", "read_Bps", "stream_load_handled_qps", "stream_load_received_Bps");
  static final List<String> eight =
      List.of(
          "read_qps",
          "read_Bps",
          "stream_load_handled_qps",
          "stream_load_received_Bps",
          "connections",
          "latency_p95_ms",
          "cpu_pct",
          "mem_pct");
  static final Map<String, String> sources =
      Map.of(
          "read_qps",
          "starrocks_fe_query_total",
          "read_Bps",
          "starrocks_be_query_scan_bytes",
          "stream_load_handled_qps",
          "starrocks_be_streaming_load_requests_total",
          "stream_load_received_Bps",
          "starrocks_be_streaming_load_bytes",
          "connections",
          "starrocks_fe_connection_total");
  static final Map<String, String> labels =
      new LinkedHashMap<>(
          Map.ofEntries(
              Map.entry("read_qps", "业务 QPS"),
              Map.entry("read_Bps", "BE 查询扫描吞吐"),
              Map.entry("stream_load_handled_qps", "Stream Load 处理速率（含失败）"),
              Map.entry("stream_load_received_Bps", "Stream Load 接收吞吐（含失败）"),
              Map.entry("write_qps", "客户端写入尝试"),
              Map.entry("write_Bps", "成功载荷吞吐"),
              Map.entry("successful_batches", "成功批次"),
              Map.entry("latency_p95_ms", "集群查询 P95"),
              Map.entry("fe_p95_ms", "单 FE 成功查询 P95"),
              Map.entry("cpu_pct", "CPU 使用率"),
              Map.entry("mem_pct", "内存使用率"),
              Map.entry("disk_pct", "磁盘使用率"),
              Map.entry("connections", "总连接数"),
              Map.entry("compaction_score", "Compaction 分数"),
              Map.entry("active_connections", "活跃连接")));

  static {
    for (int p : Latency.LEVELS) labels.put(Latency.key(p), "集群查询 P" + p);
    EngineMetrics.specs.forEach((k, v) -> labels.putIfAbsent(k, v.s("title")));
  }

  final Db db;
  final Settings cfg;

  Metrics(Db db, Settings cfg) {
    this.db = db;
    this.cfg = cfg;
  }

  static String unit(String k) {
    if (EngineMetrics.specs.containsKey(k)) return EngineMetrics.specs.get(k).s("unit");
    return k.endsWith("Bps")
        ? "B/s"
        : k.endsWith("qps")
            ? k.startsWith("read") ? "query/s" : "request/s"
            : k.endsWith("_ms")
                ? "ms"
                : k.endsWith("_pct") ? "%" : k.equals("successful_batches") ? "batch/s" : "count";
  }

  static Double read(String text, String key, String type) {
    String metric = sources.getOrDefault(key, key);
    if (!Pattern.compile("(?m)^# TYPE " + Pattern.quote(metric) + " " + type + "\\s*$")
        .matcher(text)
        .find()) return null;
    Matcher m =
        Pattern.compile("(?m)^" + Pattern.quote(metric) + "[ \\t]+([0-9.eE+-]+)[ \\t]*$")
            .matcher(text);
    if (!m.find()) return null;
    double v;
    try {
      v = Double.parseDouble(m.group(1));
    } catch (NumberFormatException bad) {
      return null;
    }
    return m.find() || !Double.isFinite(v) || v < 0 ? null : v;
  }

  record Connections(Double value, String source) {}

  // Avoid summing a global series with its breakdown. Reject duplicate or incomplete breakdowns.
  static Connections connections(String text) {
    Double total = read(text, "connections", "gauge");
    if (total != null && total == Math.rint(total)) return new Connections(total, "GLOBAL");
    var users = new EngineMetrics(text).parts("starrocks_fe_connection_total", "user");
    long lines =
        text.lines()
            .filter(
                l ->
                    l.startsWith("starrocks_fe_connection_total{")
                        || l.startsWith("starrocks_fe_connection_total ")
                        || l.startsWith("starrocks_fe_connection_total\t"))
            .count();
    if (users.isEmpty()
        || users.size() != lines
        || users.containsKey("")
        || users.values().stream().anyMatch(d -> d != Math.rint(d)))
      return new Connections(null, "UNKNOWN");
    double sum = users.values().stream().mapToDouble(Double::doubleValue).sum();
    return Double.isFinite(sum) ? new Connections(sum, "USERS") : new Connections(null, "UNKNOWN");
  }

  static String singleFe(List<J> fes) {
    return fes.size() == 1 ? fes.getFirst().s("id") : "";
  }

  static J delta(double prev, double value, long elapsed, long interval, boolean same) {
    if (!same || prev > value) return j("quality", "RESET");
    if (elapsed <= 0 || elapsed > interval * 2.5) return j("quality", "GAP");
    return j(
        "quality",
        "OK",
        "value",
        (value - prev) * 1000 / elapsed,
        "delta",
        value - prev,
        "ms",
        elapsed);
  }

  long series(String c, String target, String k) {
    db.run(
        "insert into metric_series values(null,?,?,?,?,'{}',?,?,2) on duplicate key update"
            + " id=last_insert_id(id)",
        c,
        target,
        k,
        hash("{}"),
        unit(k),
        cfg.mock() ? "SYNTHETIC" : "STARROCKS");
    return Long.parseLong(db.id());
  }

  J sample(String c, String target, String k, double value, String gen, long at, long interval) {
    long id = series(c, target, k);
    J point;
    if ((primary.contains(k) || EngineMetrics.counter(k))) {
      J last =
          db.one(
              "select observed_at t,counter_value v,source_generation g from metric_baseline where"
                  + " series_id=? for update",
              id);
      if (last != null && ms(last.s("t")) >= at) return j("quality", "GAP");
      point =
          last == null
              ? j("quality", "GAP")
              : delta(
                  last.num("v"),
                  value,
                  at - ms(last.s("t")),
                  interval,
                  !gen.isEmpty() && gen.equals(last.s("g")));
      db.run("replace into metric_baseline values(?,?,?,?,1)", id, ts(at), "" + value, gen);
    } else point = j("value", value, "quality", "OK", "ms", interval);
    point(id, at, point);
    return point;
  }

  void point(long id, long at, J p) {
    Object v = p.get("value");
    db.run(
        "replace into metric_point values(?,0,?,?,?,?,?,?,?,?,?,null)",
        id,
        ts(at),
        v,
        v,
        v,
        v,
        p.get("delta"),
        p.n("ms"),
        v == null ? 0 : 1,
        p.s("quality"));
  }

  void aggregate(String c, String key, List<J> values, int expected, long at) {
    List<J> good = values.stream().filter(v -> v.containsKey("value")).toList();
    J p =
        j(
            "quality",
            good.isEmpty()
                ? values.stream().anyMatch(v -> v.s("quality").equals("RESET")) ? "RESET" : "GAP"
                : good.size() == expected ? "OK" : "PARTIAL");
    if (!good.isEmpty())
      p.with(
          "value",
          good.stream().mapToDouble(v -> v.num("value")).sum(),
          "delta",
          primary.contains(key) ? good.stream().mapToDouble(v -> v.num("delta")).sum() : null,
          "ms",
          good.stream().mapToLong(v -> v.n("ms")).min().orElse(0));
    point(series(c, "cluster", key), at, p);
  }

  // 只有审计确实到达的时段才可计零。缺失的时段保留断点，不回退到 FE 总计数。
  List<J> businessQps(String c, String node, long from, long to, long step, long interval) {
    boolean cluster = node.equals("cluster");
    long expected =
        cluster
            ? db.count(
                "select count(*) from sr_node where cluster_id=? and node_kind='FE' and retired_at"
                    + " is null",
                c)
            : 1;
    var rows =
        db.rows(
            """
select (unix_timestamp(started_at)*1000-?) div ? idx,
       sum(case when %s then 1 else 0 end) amount,
       count(distinct fe_node_id, mod(unix_timestamp(started_at)*1000-?, ?) div ?) covered
from query_exec
where cluster_id=? and started_at>=? and started_at<? and origin_label='AUDIT'
  and state_code in ('SUCCESS','FAILED','TIMEOUT','CANCELLED')
  and (? or fe_node_id=?)
group by idx order by idx
"""
                .formatted(SqlSource.BUSINESS_SQL),
            from,
            step,
            from,
            step,
            interval,
            c,
            ts(from),
            ts(to),
            cluster,
            cluster ? null : node);
    for (var row : rows) {
      long duration = Math.min(step, to - from - step * row.n("idx"));
      double rate = row.n("amount") * 1000.0 / duration;
      row.with("duration", duration, "val", rate, "lo", rate, "hi", rate);
      // Repeated events from one FE in a single sample period cannot fill other periods.
      double coverage = auditCoverage(row.n("covered"), expected, duration, interval);
      row.with("auditCoverage", coverage);
      if (coverage < 1) row.with("bad", true, "detail", "未确认全部 FE 和采集周期的审计覆盖");
    }
    return rows;
  }

  static double auditCoverage(long covered, long expected, long duration, long interval) {
    long periods = Math.ceilDiv(duration, interval);
    return Math.min(1d, (double) covered / (Math.max(1, expected) * periods));
  }

  List<J> buckets(String c, String node, String key, long from, long to, long step) {
    if (!cfg.mock() && node.equals("cluster") && key.equals("latency_p95_ms"))
      return Distributions.buckets(db, c, from, to, step);
    if (node.equals("cluster") && in(key, "write_qps", "write_Bps", "successful_batches")) {
      boolean attempt = key.equals("write_qps"), size = key.equals("write_Bps");
      String amount = size ? "if(count(amount_bytes)=count(*),sum(amount_bytes),null)" : "count(*)";
      return db
          .rows(
              "select floor((unix_timestamp(event_at)*1000-?)/?) idx,("
                  + amount
                  + ")*1000/? val,"
                  + amount
                  + " amount,? duration,1 bad from io_event where cluster_id=? and kind=? and"
                  + " outcome=? and event_at>=? and event_at<? group by idx order by idx",
              from,
              step,
              step,
              step,
              c,
              attempt ? "ATTEMPT" : "FINISH",
              attempt ? "SENT" : "SUCCESS",
              ts(from),
              ts(to))
          .stream()
          .map(r -> r.with("lo", r.get("val"), "hi", r.get("val")))
          .toList();
    }
    J retention =
        db.need("select policy_json p from sr_cluster where id=?", c).obj("p").obj("retention");
    long rawStart = (now() - retention.n("rawMetricHours", 48) * 3600000L + 59999) / 60000 * 60000;
    long minuteStart =
        (now() - retention.n("minuteDays", 14) * 86400000L + 899999) / 900000 * 900000;
    return db.rows(
        """
select floor((unix_timestamp(p.bucket_at)*1000-?)/?) idx,
%s val,min(value_min) lo,max(value_max) hi,sum(delta_sum) amount,
min(if(p.step_sec=0,cast(unix_timestamp(p.bucket_at)*1000 as signed),null)) firstMs,
max(if(p.step_sec=0,cast(unix_timestamp(p.bucket_at)*1000 as signed),null)) lastMs,
sum(valid_ms) duration,max(quality='RESET') resetFlag,max(quality<>'OK') bad
from metric_point p join metric_series s on p.series_id=s.id
where cluster_id=? and target_key=? and metric_key=? and semantics_rev=2 and step_sec=case when bucket_at>=? then 0 when bucket_at>=? then 60 else 900 end and bucket_at>=? and bucket_at<?
group by idx order by idx
"""
            .formatted(
                key.equals("connections") || key.matches("fe_p(50|75|90|95|99)_ms")
                    ? "substring_index(group_concat(p.value_last order by p.bucket_at"
                        + " desc),',',1)+0"
                    : "sum(p.value_avg*valid_ms)/nullif(sum(valid_ms),0)"),
        from,
        step,
        c,
        node,
        key,
        ts(rawStart),
        ts(minuteStart),
        ts(from),
        ts(to));
  }

  static List<J> points(
      List<J> rows, long from, long to, long step, long interval, boolean counter) {
    Map<Long, J> by = new HashMap<>();
    rows.forEach(r -> by.put(r.n("idx"), r));
    List<J> points = new ArrayList<>();
    for (long t = from, i = 0; t < to; t += step, i++) {
      J r = by.getOrDefault(i, j());
      double rate = Math.min(1, r.num("duration") / Math.max(interval, Math.min(step, to - t)));
      if (r.containsKey("auditCoverage")) rate = r.num("auditCoverage");
      String q =
          !r.containsKey("val")
              ? r.b("resetFlag") ? "RESET" : "GAP"
              : r.b("bad") || rate < 0.8 ? "PARTIAL" : "OK";
      points.add(
          j(
              "at",
              iso(t),
              "value",
              r.get("val"),
              "quality",
              q,
              "coverage",
              rate,
              "reason",
              r.containsKey("detail")
                  ? r.s("detail")
                  : switch (q) {
                    case "RESET" -> "计数器重置";
                    case "PARTIAL" -> "部分采样";
                    case "GAP" ->
                        !r.containsKey("firstMs")
                            ? "此时段没有采样记录，未记录具体原因"
                            : counter ? "计数器缺少有效基线或间隔过长，无法计算速率" : "本次采集未产生有效指标值";
                    default -> null;
                  }));
    }
    if (to - from < points.size() * step) points.getLast().with("until", iso(to));
    // 区分没有记录的时间桶与已采到计数器、但无法计算速率的时间桶。
    for (int i = 0; i < points.size(); i++) {
      if (by.containsKey((long) i)) continue;
      int first = i;
      while (i + 1 < points.size() && !by.containsKey((long) i + 1)) i++;
      J left = by.get((long) first - 1), right = by.get((long) i + 1);
      if (left == null
          || right == null
          || !left.containsKey("lastMs")
          || !right.containsKey("firstMs")) continue;
      long elapsed = right.n("firstMs") - left.n("lastMs");
      String reason =
          String.format(Locale.ROOT, "相邻采样间隔 %.1f 秒，", elapsed / 1000.0)
              + (elapsed < interval * 1.5 ? "采样时间跨过时段边界" : "超过采集周期");
      J after = points.get(i + 1);
      if (counter && elapsed > interval * 2.5 && after.s("quality").equals("GAP")) {
        reason =
            String.format(
                Locale.ROOT,
                "采样间隔 %.1f 秒，超过 %.1f 秒上限，需重建计数器基线",
                elapsed / 1000.0,
                interval * 2.5 / 1000.0);
        after.with("reason", reason);
      }
      for (int j = first; j <= i; j++) points.get(j).with("reason", reason);
    }
    return points;
  }

  static double weighted(List<J> rows) {
    double sum = 0, duration = 0;
    for (J r : rows)
      if (r.containsKey("val")) {
        double weight = r.num("duration");
        duration += weight;
        sum += r.num("val") * weight;
      }
    return duration == 0 ? 0 : sum / duration;
  }

  String missingDistribution(String c) {
    J r =
        db.one(
            "select last_error reason from collector_state where cluster_id=? and"
                + " collector_key='latency_distribution'",
            c);
    J discovery = db.doc(c, Sources.DISCOVERY);
    if (r == null
        || r.s("reason").equals("NO_DISTRIBUTION")
        || (discovery.s("latencyTable").isBlank() && discovery.s("latencyTableError").isBlank()))
      return "缺少全 FE 耗时分布，请在前端节点查看各 FE 的 P95";
    if (!r.s("reason").isBlank() && !r.s("reason").equals("NO_EVIDENCE"))
      return "耗时分布采集异常，请检查数据表和监控账号权限";
    return db.doc(c, "distributionQuality").s("reason", "当前窗口无有效耗时样本");
  }

  String missingSample(Request x, String key, String node, String fallback) {
    if (cfg.mock()) return fallback;
    boolean host = in(key, "cpu_pct", "mem_pct") && node.equals("cluster");
    String kind =
        sources.containsKey(key)
            ? (in(key, "read_qps", "connections") ? "FE" : "BE")
            : EngineMetrics.specs.getOrDefault(key, j()).s("kind");
    if (!host && !in(kind, "FE", "BE")) return fallback;
    if (x.latestCollectors == null)
      x.latestCollectors =
          db.rows(
              "select s.collector_key collector,s.target_key target,s.last_error reason,n.node_kind"
                  + " kind from collector_state s left join sr_node n on s.cluster_id=n.cluster_id"
                  + " and s.target_key=cast(n.id as char) and n.retired_at is null where"
                  + " s.cluster_id=? and s.collector_key in ('metrics','host_metrics')",
              x.c);
    return missingReason(x.latestCollectors, host, kind, node, fallback);
  }

  static String missingReason(
      List<J> statuses, boolean host, String kind, String node, String fallback) {
    if (host) {
      for (J s : statuses)
        if (s.s("collector").equals("host_metrics") && !s.s("reason").isEmpty())
          return s.s("reason").equals("NO_HOST_MAPPING") ? "未配置物理主机采集源" : "主机采集失败，请检查主机采集源";
      return fallback;
    }
    List<J> relevant =
        statuses.stream()
            .filter(
                s ->
                    s.s("collector").equals("metrics")
                        && kind.equals(s.s("kind"))
                        && (node.equals("cluster") || node.equals(s.s("target"))))
            .toList();
    if (relevant.isEmpty() || relevant.stream().anyMatch(s -> s.s("reason").isBlank()))
      return fallback;
    String issue =
        relevant.stream()
                .allMatch(
                    s -> in(s.s("reason"), "HttpTimeoutException", "HttpConnectTimeoutException"))
            ? "访问超时"
            : relevant.stream().allMatch(s -> s.s("reason").equals("NO_APPROVED_ENDPOINT"))
                ? "不可用，请检查节点状态和地址"
                : "采集失败";
    return "当前 " + kind + " 指标端点" + issue;
  }

  boolean quietWindow(Request x, long from, long to) {
    return !x.latencyWindows
        .computeIfAbsent(
            "idle:" + x.c + ":" + from + ":" + to,
            ignored ->
                db.rows(
                    """
select 1 present where exists(select 1 from latency_distribution
  where cluster_id=? and bucket_at>=? and bucket_at<? and samples=0)
  or exists(select 1 from query_exec where cluster_id=? and started_at>=? and started_at<? and origin_label='AUDIT')
""",
                    x.c,
                    ts(from),
                    ts(to),
                    x.c,
                    ts(from),
                    ts(to)))
        .isEmpty();
  }

  List<J> latency(Request x, String key, long from, long to, long step) {
    String cache = x.c + ":" + from + ":" + to + ":" + step;
    var rows = x.latencyWindows.computeIfAbsent(cache, i -> Latency.read(db, x.c, from, to, step));
    if (!rows.isEmpty()) return Latency.project(rows, key);
    // A quiet audit window must not silently switch to FE-reported percentiles.
    if (quietWindow(x, from, to)) return List.of();
    var fes =
        x.latencyWindows.computeIfAbsent(
            "fes:" + x.c,
            i ->
                db.rows(
                    "select id from sr_node where cluster_id=? and node_kind='FE' and retired_at is"
                        + " null",
                    x.c));
    String feKey = key.replace("latency_", "fe_");
    if (fes.size() == 1)
      return buckets(x.c, fes.getFirst().s("id"), feKey, from, to, step).stream()
          .filter(r -> r.containsKey("val"))
          .map(r -> r.with("basis", "单 FE 直报", "detail", "单 FE 直报"))
          .toList();
    return Latency.maxima(
        fes.stream().map(n -> buckets(x.c, n.s("id"), feKey, from, to, step)).toList());
  }

  // Only an observed collector failure counts as an interruption. Missing events alone are not
  // failures.
  static String collector(String k, String node, String basis) {
    if (basis.equals("节点审计") || in(k, "read_qps", "fe_queries")) return "audit";
    if (k.startsWith("latency_p")) {
      return switch (basis) {
        case "完整分布" -> "latency_distribution";
        case "单 FE 直报", "FE 最大值" -> "metrics";
        default -> "audit";
      };
    }
    if (k.startsWith("fe_host_")) return "host_metrics";
    if (k.equals("disk_pct")) return "topology";
    if (in(k, "cpu_pct", "mem_pct")) return node.equals("cluster") ? "host_metrics" : "topology";
    return switch (k) {
      case "topology_down", "online_pct" -> "topology";
      case "write_qps" -> "attempts";
      case "write_Bps", "successful_batches" -> "stream";
      default -> "metrics";
    };
  }

  static String failureReason(String code) {
    return switch (code) {
      case "HttpTimeoutException",
          "HttpConnectTimeoutException",
          "SocketTimeoutException",
          "TIMEOUT" ->
          "采集请求超时";
      case "IOException", "ConnectException", "SSH_CONNECT" -> "采集连接异常";
      case "DENIED", "SSH_AUDIT_DENIED" -> "采集账号权限不足";
      case "AUDIT_LINE_LONG" -> "审计日志单行超出采集器读取限制";
      case "SSH_LOGIN" -> "SSH 登录失败";
      case "SSH_HOST_KEY" -> "SSH 主机指纹校验失败";
      case "SSH_AUDIT_NOT_FOUND" -> "未找到 FE 审计日志";
      case "SSH_AUDIT_READ", "SSH_READ", "SSH_SFTP" -> "SSH 读取失败";
      case "HOST_PARTIAL" -> "部分主机未返回指标";
      case "WRONG_METRICS" -> "指标端点返回内容异常";
      case "NO_TOPOLOGY" -> "未取得集群拓扑";
      case "NO_EVIDENCE", "NO_SAMPLE" -> "数据源未返回有效样本";
      default -> "采集器报告失败，未记录具体原因";
    };
  }

  static boolean annotate(
      List<J> ps,
      List<J> gaps,
      String k,
      String node,
      String basis,
      long start,
      long stop,
      long step) {
    boolean marked = false;
    String source = collector(k, node, basis);
    for (J p : ps) {
      if (!p.s("quality").equals("GAP")) continue;
      if (source.equals("audit"))
        p.with("reason", in(k, "read_qps", "fe_queries") ? "此时段没有 SQL 审计记录" : "暂无业务查询样本");
      else if (source.equals("latency_distribution")) p.with("reason", "此时段无查询耗时分布样本");
      else if (source.equals("attempts")) p.with("reason", "无写入尝试记录");
      else if (source.equals("stream")) p.with("reason", "无有效的成功写入样本");
    }
    String kind =
        sources.containsKey(k)
            ? (in(k, "read_qps", "connections") ? "FE" : "BE")
            : k.startsWith("latency_p") ? "FE" : "";
    for (J gap : gaps) {
      if (!source.equals(gap.s("collector"))) continue;
      if (!node.equals("cluster") && !in(gap.s("target"), node, "cluster")) continue;
      if (!kind.isEmpty() && !in(gap.s("kind"), "", kind)) continue;
      long a = gap.n("beg"), b = gap.n("end", stop);
      if (a >= stop || b <= start) continue;
      boolean recovered = gap.containsKey("end");
      int first = (int) ((Math.max(start, a) - start) / step);
      for (int i = first; i < ps.size() && start + i * step < b; i++) {
        J p = ps.get(i);
        if (p.b("interrupted")) continue;
        boolean complete =
            p.containsKey("value") && p.s("quality").equals("OK") && p.num("coverage") >= 1;
        if (recovered && complete) continue;
        marked = true;
        p.with(
            "interrupted",
            recovered ? null : true,
            "recoveredGap",
            recovered ? true : null,
            "reason",
            failureReason(gap.s("code")));
        if (p.s("quality").equals("OK")) p.with("quality", "PARTIAL");
      }
    }
    return marked;
  }

  J series(Request x, String k, String node) {
    valid(labels.containsKey(k));
    long from = x.from(), to = x.to(), span = to - from;
    valid(span > 0 && span <= 32L * 86400000);
    long interval = db.doc(x.c, "health").n("interval", 15) * 1000;
    long step =
        Math.max(
            interval,
            Math.max((span + 599999) / 600000 * 1000, Math.min(86400, x.p.n("stepSec")) * 1000));
    boolean distribution = !cfg.mock() && node.equals("cluster") && k.startsWith("latency_p");
    if (distribution) {
      from = Latency.floor(from + 14999);
      step = Latency.floor(step + 14999);
      to = Math.max(from, Latency.floor(Math.min(to, now())));
    }
    boolean business = !cfg.mock() && in(k, "read_qps", "fe_queries");
    var rows =
        business
            ? businessQps(x.c, node, from, to, step, interval)
            : distribution ? latency(x, k, from, to, step) : buckets(x.c, node, k, from, to, step);
    // 仅整段没有直报时才使用本节点审计，避免同一曲线混合不同统计口径。
    boolean feAudit =
        !cfg.mock()
            && !node.equals("cluster")
            && in(k, "fe_p50_ms", "fe_p90_ms")
            && rows.stream().noneMatch(r -> r.containsKey("val"));
    if (feAudit) rows = Latency.feSeries(x, db, node, k, from, to, step);
    String semantics = labels.get(k);
    boolean estimated = distribution && rows.stream().anyMatch(r -> r.b("bad"));
    String basis =
        feAudit ? "节点审计" : distribution && !rows.isEmpty() ? rows.getLast().s("basis") : "";
    if (x.chartGaps == null)
      x.chartGaps =
          db.rows(
              """
select g.collector_key collector,g.target_key target,n.node_kind kind,g.reason_code code,
cast(unix_timestamp(g.started_at)*1000 as signed) beg,cast(unix_timestamp(g.ended_at)*1000 as signed) `end`
from collector_gap g left join sr_node n on n.cluster_id=g.cluster_id and cast(n.id as char)=g.target_key
where g.cluster_id=? and g.started_at<? and (g.ended_at is null or g.ended_at>?)
and g.collector_key in ('audit','metrics','host_metrics','latency_distribution','stream','attempts','topology')
""",
              x.c,
              ts(x.to()),
              ts(x.from()));
    long sampleMs = distribution ? 15000 : interval;
    boolean counter = primary.contains(k) || EngineMetrics.counter(k);
    var ps = points(rows, from, to, step, sampleMs, counter);
    boolean marked = annotate(ps, x.chartGaps, k, node, basis, from, to, step);
    if (rows.isEmpty() && !marked) ps = List.of();
    double cov = ps.stream().mapToDouble(p -> p.num("coverage")).average().orElse(0);
    J summary = j("coverage", cov, "estimated", estimated || marked || cov < 0.99);
    if (feAudit || (distribution && rows.stream().anyMatch(r -> r.containsKey("samples"))))
      summary.with("samples", rows.stream().mapToLong(r -> r.n("samples")).sum());
    var stats =
        rows.stream()
            .filter(r -> r.containsKey("val"))
            .mapToDouble(r -> r.num("val"))
            .summaryStatistics();
    if (stats.getCount() > 0) {
      summary.with(
          "average",
          weighted(rows),
          "min",
          rows.stream()
              .filter(r -> r.containsKey("lo"))
              .mapToDouble(r -> r.num("lo"))
              .min()
              .orElseThrow(),
          "max",
          rows.stream()
              .filter(r -> r.containsKey("hi"))
              .mapToDouble(r -> r.num("hi"))
              .max()
              .orElseThrow(),
          "current",
          ps.reversed().stream()
              .limit(2)
              .filter(r -> r.containsKey("value"))
              .map(r -> r.get("value"))
              .findFirst()
              .orElse(null));
      if (rows.stream().anyMatch(r -> r.containsKey("amount")))
        summary.with(
            "total",
            rows.stream().mapToDouble(r -> r.num("amount")).sum(),
            "totalUnit",
            unit(k).replace("/s", ""),
            "totalQuality",
            cov > .99 ? "OK" : "PARTIAL");
    }
    String source = cfg.mock() ? "合成样本" : sources.getOrDefault(k, "StarRocks");
    if (!cfg.mock() && in(k, "cpu_pct", "mem_pct"))
      source = node.equals("cluster") ? "Linux 主机 · 按核数或内存加权" : "SHOW BACKENDS · BE 口径";
    if (!cfg.mock()
        && EngineMetrics.specs.containsKey(k)
        && (!node.equals("cluster") || EngineMetrics.specs.get(k).s("kind").equals("集群")))
      source = EngineMetrics.specs.get(k).s("source");
    if (!cfg.mock() && k.equals("connections")) {
      J info = db.doc(x.c, "collection.rates").obj(node);
      source =
          switch (info.s("connection")) {
            case "USERS" -> "按用户分项求和";
            case "GLOBAL" -> "FE 直报总数";
            case "MIXED" -> "各 FE 分别取直报总数或用户分项合计";
            default -> "FE 直报总数优先，缺失时汇总用户分项";
          };
      if (info.b("partial")) source += " · 仅部分 FE 有数据";
    }
    if (distribution && !rows.isEmpty()) {
      String percentile = k.split("_")[1].toUpperCase(Locale.ROOT);
      boolean mixed = rows.stream().anyMatch(r -> !r.s("basis").equals(basis));
      semantics =
          mixed
              ? "查询 " + percentile + "（多来源）"
              : switch (basis) {
                case "完整分布" -> "集群查询 " + percentile;
                case "审计样本" -> "审计样本 " + percentile;
                case "全 FE 审计" -> "集群审计 " + percentile;
                case "单 FE 直报" -> "单 FE 查询 " + percentile;
                default -> "各 FE " + percentile + " 最大值";
              };
      source = rows.getLast().s("detail");
    }
    boolean fact = in(k, "write_qps", "write_Bps", "successful_batches");
    if (fact) {
      source = k.equals("write_qps") ? "客户端尝试事件 · 部分覆盖" : "Stream Load FINISHED · 部分覆盖";
      summary.with("estimated", true, "totalQuality", "PARTIAL");
    }
    if (stats.getCount() == 0)
      source =
          switch (k) {
            case "write_qps" -> "未接入客户端尝试事件";
            case "write_Bps" -> "未校准成功载荷字节";
            case "latency_p50_ms", "latency_p90_ms", "latency_p95_ms", "latency_p99_ms" ->
                "暂无有效样本，请检查 SQL 审计或 FE 指标";
            case "connections" -> "所选窗口无有效连接样本";
            default -> "暂无可信样本或未接入";
          };
    if (business) {
      source = rows.isEmpty() ? "该时段没有 SQL 审计记录，请检查 FE 审计采集" : "SQL 审计 · 业务查询和数据变更（含失败）";
      if (rows.stream().anyMatch(r -> r.b("bad"))) {
        source += " · 部分时段未确认全部 FE 和采集周期的覆盖";
        summary.with("estimated", true, "totalQuality", "PARTIAL");
      }
    } else if (feAudit) {
      semantics = labels.get(k) + "（审计）";
      source = rows.isEmpty() ? "该 FE 暂无成功业务查询审计样本" : "本节点 SQL 审计";
    } else if (stats.getCount() == 0 && to >= now() - Math.max(interval * 3, 60000))
      source = missingSample(x, k, node, source);
    if (rows.isEmpty() && distribution && quietWindow(x, from, to)) {
      source = "暂无业务查询样本";
      summary.with("samples", 0);
    }

    if (marked && stats.getCount() == 0)
      source = ps.stream().anyMatch(p -> p.b("interrupted")) ? "采集中断，暂无有效样本" : "采集已恢复，历史数据缺失";
    J out =
        j(
            "metric",
            k,
            "unit",
            unit(k),
            "source",
            source,
            "semantics",
            semantics,
            "stepSec",
            step / 1000,
            "points",
            ps,
            "summary",
            summary,
            "asOf",
            time(),
            "semanticsRev",
            business ? 3 : 2,
            "eventBasis",
            fact
                ? k.equals("write_qps") ? "ATTEMPT" : "FINISH"
                : business ? "AUDIT_START" : counter ? "COUNTER_DELTA" : "SAMPLE",
            "nodeId",
            node.equals("cluster") ? null : node);
    return out;
  }
}

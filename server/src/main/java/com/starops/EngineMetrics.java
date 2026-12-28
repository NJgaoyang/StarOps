package com.starops;

import static com.starops.J.*;

import java.util.*;
import java.util.regex.*;
import java.util.stream.*;

/** Bounded node-level projections. Raw label values never become series or audit attributes. */
final class EngineMetrics {
  static final Map<String, J> specs = new LinkedHashMap<>();
  static final Set<String> sources = new TreeSet<>();

  static {
    J root = resource("/contracts/monitoring.json").obj("metrics");
    for (String key : root.keySet()) {
      J spec = root.obj(key);
      specs.put(key, spec);
      if (!in(spec.s("mode"), "down", "existing")) sources.add(spec.s("source"));
    }
    sources.add("starrocks_be_disks_avail_capacity");
    sources.add("starrocks_fe_tablet_max_compaction_score");
  }

  static boolean counter(String key) {
    return specs.containsKey(key) && in(specs.get(key).s("mode"), "counter", "network");
  }

  static long maximum(String key) {
    return specs.containsKey(key)
        ? specs.get(key).n("limit")
        : key.equals("latencyP95Ms") ? 60000 : 100;
  }

  static void provision(Db db, String c) {
    Set<String> existing =
        new HashSet<>(
            db.sql.queryForList(
                "select rule_key from alert_rule where cluster_id=?", String.class, c));
    specs.forEach(
        (k, s) -> {
          if (existing.contains(k) || s.n("threshold") == 0) return;
          J rule =
              j(
                  "enabled",
                  true,
                  "severity",
                  "WARNING",
                  "expressionKey",
                  k,
                  "threshold",
                  s.n("threshold"),
                  "durationSec",
                  s.s("mode").equals("down") ? 300 : 120,
                  "recoverySec",
                  60,
                  "version",
                  1);
          db.run(
              "insert into alert_rule values(null,?,?,?,'WARNING',1,?,1,0,now(3))",
              c,
              k,
              s.s("kind") + " " + s.s("title"),
              json(rule));
        });
  }

  static final Pattern line =
      Pattern.compile(
          "(?m)^([a-zA-Z_][a-zA-Z0-9_]*)(?:\\{([^\\r"
              + "\\n"
              + "]*)})?[ \\t]+([0-9.eE+-]+)(?:[ \\t]+[0-9]+)?[ \\t]*\\r"
              + "?$");
  static final Pattern tag = Pattern.compile("([a-zA-Z_][a-zA-Z0-9_]*)=\"((?:[^\"\\\\]|\\\\.)*)\"");

  record Sample(Map<String, String> tags, double value) {}

  private final Map<String, List<Sample>> rows = new HashMap<>();

  EngineMetrics(String text) {
    Matcher m = line.matcher(text);
    while (m.find()) {
      if (!sources.contains(m.group(1))) continue;
      double value;
      try {
        value = Double.parseDouble(m.group(3));
      } catch (NumberFormatException bad) {
        continue;
      }
      if (!Double.isFinite(value) || value < 0) continue;
      Map<String, String> tags = new HashMap<>();
      if (m.group(2) != null) {
        Matcher t = tag.matcher(m.group(2));
        while (t.find()) tags.put(t.group(1), t.group(2));
        if (tags.isEmpty() && !m.group(2).isBlank()) continue;
      }
      rows.computeIfAbsent(m.group(1), k -> new ArrayList<>()).add(new Sample(tags, value));
    }
  }

  Map<String, Double> parts(String source, String label) {
    Map<String, Double> parts = new TreeMap<>();
    for (Sample s : rows.getOrDefault(source, List.of())) {
      if (s.tags.size() != 1 || !s.tags.containsKey(label)) continue;
      String value = s.tags.get(label);
      if (label.equals("device") && value.equals("lo")) continue;
      if (parts.put(value, s.value) != null) return Map.of();
    }
    return parts;
  }

  Double value(J spec) {
    String source = spec.s("source"), mode = spec.s("mode");
    List<Sample> r = rows.getOrDefault(source, List.of());
    if (r.isEmpty()) return null;
    if (in(mode, "ROLLUP", "SCHEMA_CHANGE")) {
      var jobs =
          r.stream()
              .filter(
                  s ->
                      "alter".equals(s.tags.get("job"))
                          && mode.equals(s.tags.get("type"))
                          && "running".equalsIgnoreCase(s.tags.get("state")))
              .toList();
      return jobs.size() == 1 ? jobs.getFirst().value : null;
    }
    if (mode.startsWith("quantile")) {
      var quantiles = parts(source, "quantile");
      String q = "0." + mode.substring(8);
      return quantiles.getOrDefault(q, quantiles.get(q.replaceFirst("0$", "")));
    }
    if (mode.equals("group"))
      return r.stream()
          .filter(s -> "99_quantile".equals(s.tags.get("type")))
          .map(Sample::value)
          .max(Double::compare)
          .orElse(null);
    if (mode.equals("threads")) return parts(source, "type").get("count");
    if (mode.equals("heap")) {
      var heap = parts(source, "type");
      if (!heap.containsKey("used") || heap.getOrDefault("max", 0d) <= 0) return null;
      return heap.get("used") * 100 / heap.get("max");
    }
    if (mode.equals("disk")) {
      var total = parts(source, "path");
      var avail = parts("starrocks_be_disks_avail_capacity", "path");
      if (total.isEmpty() || !total.keySet().equals(avail.keySet())) return null;
      double peak = 0;
      for (String path : total.keySet()) {
        double size = total.get(path), free = avail.get(path);
        if (size <= 0 || free > size) return null;
        peak = Math.max(peak, 100 * (1 - free / size));
      }
      return peak;
    }
    if (in(mode, "db", "users", "network")) {
      var map = parts(source, mode.equals("db") ? "db" : mode.equals("users") ? "user" : "device");
      return map.isEmpty() ? null : map.values().stream().mapToDouble(v -> v).sum();
    }
    if (r.size() != 1 || !r.getFirst().tags.isEmpty()) return null;
    return r.getFirst().value / (mode.equals("bytes") ? 1048576d : 1);
  }

  static Map<String, J> collect(
      Metrics metrics,
      String c,
      List<J> nodes,
      Map<String, String> bodies,
      long at,
      long interval) {
    Map<String, J> observed = new HashMap<>();
    for (J n : nodes) {
      String id = n.s("id"), kind = n.s("kind"), text = bodies.get(id);
      EngineMetrics samples = new EngineMetrics(text == null ? "" : text);
      J facts = j();
      observed.put(id, facts);
      for (var e : specs.entrySet()) {
        var spec = e.getValue();
        String k = e.getKey(), mode = spec.s("mode");
        if (!kind.equals(spec.s("kind")) || mode.equals("existing")) continue;
        Double raw =
            mode.equals("down") ? Double.valueOf(text == null ? 1 : 0) : samples.value(spec);
        if (raw == null || !Double.isFinite(raw)) continue;
        String gen = n.s("startedAt");
        if (mode.equals("network") && !gen.isBlank())
          gen += ":" + hex(samples.parts(spec.s("source"), "device").keySet()).substring(0, 12);
        J point = metrics.sample(c, id, k, raw, gen, at, interval);
        if (point.containsKey("value") && (spec.n("threshold") > 0 || k.equals("fe_p95_ms")))
          facts.with(k, point.get("value"));
      }
    }
    return observed;
  }
}

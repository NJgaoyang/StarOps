package com.starops;

import static com.starops.J.*;

import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

/**
 * Map each reported host to an operator-approved physical machine. Never use process memory as host
 * memory.
 */
final class HostMetrics {
  static J local() throws Exception {
    return linux(
        Files.readAllLines(Path.of("/proc/stat")),
        Files.readAllLines(Path.of("/proc/meminfo")),
        Files.readString(Path.of("/proc/sys/kernel/random/boot_id")).strip());
  }

  static J linux(List<String> stat, List<String> memory, String boot) {
    valid(!stat.isEmpty() && stat.getFirst().startsWith("cpu ") && !boot.isBlank());
    String[] cols = stat.getFirst().split("\\s+");
    long ticks = 0;
    for (int i = 1; i <= 8; i++) ticks += Long.parseLong(cols[i]);
    Map<String, Long> mem = new HashMap<>();
    for (String line : memory) {
      String[] a = line.split("\\s+");
      mem.put(a[0], Long.valueOf(a[1]));
    }
    return j(
        "boot",
        boot,
        "ticks",
        ticks,
        "idle",
        Long.parseLong(cols[4]),
        "cores",
        stat.stream().filter(s -> s.matches("cpu\\d+ .*")).count(),
        "total",
        mem.get("MemTotal:") * 1024,
        "available",
        mem.get("MemAvailable:") * 1024);
  }

  static J exported(String body) {
    J v = j();
    Set<String> keys = new HashSet<>(), cores = new HashSet<>();
    Pattern p =
        Pattern.compile("node_cpu_seconds_total\\{cpu=\"(\\d+)\",mode=\"([a-z]+)\"} (\\S+)");
    double ticks = 0, idle = 0;
    for (String line : body.split("\n")) {
      Matcher m = p.matcher(line);
      if (m.matches()
          && in(
              m.group(2), "idle", "system", "user", "nice", "softirq", "irq", "steal", "iowait")) {
        valid(keys.add(m.group(1) + m.group(2)));
        double value = Double.parseDouble(m.group(3));
        valid(Double.isFinite(value) && value >= 0);
        ticks += value;
        if (m.group(2).equals("idle")) {
          cores.add(m.group(1));
          idle += value;
        }
      }
      if (line.startsWith("node_memory_MemTotal_bytes "))
        v.with("total", Double.parseDouble(line.split(" ")[1]));
      if (line.startsWith("node_memory_MemAvailable_bytes "))
        v.with("available", Double.parseDouble(line.split(" ")[1]));
      if (line.startsWith("node_boot_time_seconds ")) v.with("boot", line.split(" ")[1]);
    }
    valid(!cores.isEmpty() && keys.size() == 8 * cores.size());
    return v.with("cores", cores.size(), "ticks", ticks, "idle", idle);
  }

  static J summarize(J before, J snapshot, long interval) {
    double busy = 0, cores = 0, used = 0, total = 0;
    long elapsed = snapshot.n("at") - before.n("at");
    boolean continuous =
        elapsed > 0
            && elapsed <= interval * 2.5
            && snapshot.obj("hosts").keySet().equals(before.obj("hosts").keySet());
    for (String k : snapshot.obj("hosts").keySet()) {
      J v = snapshot.obj("hosts").obj(k), old = before.obj("hosts").obj(k);
      valid(
          v.num("total") > 0
              && v.containsKey("available")
              && v.num("available") >= 0
              && v.num("available") <= v.num("total")
              && v.n("cores") > 0
              && !v.s("boot").isEmpty());
      total += v.num("total");
      used += v.num("total") - v.num("available");
      double dt = v.num("ticks") - old.num("ticks"), di = v.num("idle") - old.num("idle");
      if (!v.s("boot").equals(old.s("boot"))
          || old.n("cores") != v.n("cores")
          || dt <= 0
          || di < 0
          || di > dt) continuous = false;
      else busy += v.n("cores") * (1 - di / dt);
      cores += v.n("cores");
    }
    valid(cores > 0 && Double.isFinite(total));
    return j("cpu_pct", continuous ? 100 * busy / cores : null, "mem_pct", 100 * used / total);
  }

  static J record(
      String c,
      List<J> nodes,
      Properties props,
      Metrics metrics,
      long interval,
      J all,
      boolean complete) {
    J snapshot = j("hosts", all, "at", now());
    Db db = metrics.db;
    return db.atomic(
        () -> {
          J previous = db.doc(c, "machines");
          J result = summarize(previous, snapshot, interval);
          for (var e : all.entrySet()) {
            String name = e.getKey();
            J stats =
                summarize(
                    j("at", previous.n("at"), "hosts", j(name, previous.obj("hosts").get(name))),
                    j("at", snapshot.n("at"), "hosts", j(name, e.getValue())),
                    interval);
            as(e.getValue()).merge(stats);
            for (J n : nodes)
              if (n.s("kind").equals("FE")
                  && name.equals(props.getProperty("machine." + n.s("host"))))
                for (String key : stats.keySet())
                  metrics.sample(
                      c,
                      n.s("id"),
                      "fe_host_" + key,
                      stats.num(key),
                      "",
                      snapshot.n("at"),
                      interval);
          }
          J mapping = j();
          for (J node : nodes)
            mapping.with(node.s("host"), props.getProperty("machine." + node.s("host")));
          db.save(c, "machines", snapshot.with("mapping", mapping, "complete", complete));
          if (!complete) return j();
          for (String key : result.keySet())
            metrics.sample(c, "cluster", key, result.num(key), "", snapshot.n("at"), interval);
          return result;
        });
  }
}

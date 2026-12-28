package com.starops;

import static com.starops.J.*;

import java.time.*;
import java.util.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class Metadata {
  final Db db;
  final History history;
  final Cluster registry;

  Metadata(Db db, History history, Cluster registry) {
    this.registry = registry;
    this.db = db;
    this.history = history;
  }

  Object handle(Request x, String op) {
    x.require("ADMIN");
    return switch (op) {
      case "getMetadata" -> snapshot(x.p.b("refresh")).with("last", db.doc(x.c, "cleanup"));
      case "putMetadata" -> {
        J policy = registry.settings(x.c).obj("retention").merge(x.b.obj("retention"));
        version(
            db.run(
                    "update sr_cluster set policy_json=json_set(policy_json,'$.retention',cast(? as"
                        + " json)),config_version=config_version+1,updated_at=now(3) where id=? and"
                        + " config_version=?",
                    json(policy),
                    x.c,
                    x.b.n("expectedVersion"))
                == 1);
        x.detail.with("retention", policy);
        yield registry.settings(x.c);
      }
      case "getMetadataPreview" -> history.clean(x.c, x.p, true);
      case "postMetadataCleanup" -> {
        J result = history.clean(x.c, x.b, false);
        x.detail.with("deleted", result.n("total"), "before", iso(result.n("before")));
        yield result;
      }
      default -> throw fail(404, "未找到操作");
    };
  }

  @Scheduled(initialDelay = 45000, fixedDelay = 3600000)
  void collect() {
    if (!history.cfg.cli()) snapshot(true);
  }

  // Global database usage. Rows are counted once per sample, not on every page refresh.
  synchronized J snapshot(boolean refresh) {
    J cached = db.doc("0", "capacity");
    if (!refresh && cached.containsKey("at")) return cached;
    return db.atomic(
        () -> {
          long old = db.count("select @@session.information_schema_stats_expiry");
          List<J> tables;
          try {
            db.run("set session information_schema_stats_expiry=0");
            tables =
                db.rows(
                    "select table_name name,coalesce(data_length,0)"
                        + " dataBytes,coalesce(index_length,0) indexBytes from"
                        + " information_schema.tables where table_schema=database() and"
                        + " table_type='BASE TABLE' order by data_length+index_length desc,"
                        + " table_name");
          } finally {
            db.run("set session information_schema_stats_expiry=" + old);
          }
          long bytes = 0, rows = 0;
          for (J table : tables) {
            String name = table.s("name");
            long count = db.count("select count(*) from `" + name.replace("`", "``") + "`");
            long size = table.n("dataBytes") + table.n("indexBytes");
            table.with("rowCount", count, "totalBytes", size);
            bytes += size;
            rows += count;
          }
          J result =
              compare(
                  cached,
                  j(
                      "at",
                      time(),
                      "name",
                      db.need("select database() db").s("db"),
                      "tables",
                      tables,
                      "totalBytes",
                      bytes,
                      "rowCount",
                      rows));
          return db.save("0", "capacity", result);
        });
  }

  static J compare(J previous, J sample) {
    LocalDate today = Instant.parse(sample.s("at")).atZone(BEIJING).toLocalDate();
    String date = today.toString(), yesterday = today.minusDays(1).toString();
    J baseline = previous.s("day").equals(yesterday) ? previous : previous.obj("baseline");
    if (baseline.s("day").equals(yesterday)) {
      Map<String, J> old = new HashMap<>();
      for (J row : baseline.list("tables")) old.put(row.s("name"), row);
      for (J row : sample.list("tables")) {
        J prior = old.getOrDefault(row.s("name"), j());
        row.with(
            "bytesChange",
            row.n("totalBytes") - prior.n("totalBytes"),
            "rowsChange",
            row.n("rowCount") - prior.n("rowCount"));
      }
      sample.with(
          "baseline",
          baseline.only("at day tables totalBytes rowCount"),
          "baselineAt",
          baseline.s("at"),
          "bytesChange",
          sample.n("totalBytes") - baseline.n("totalBytes"),
          "rowsChange",
          sample.n("rowCount") - baseline.n("rowCount"));
    }
    List<J> trend = new ArrayList<>();
    for (J point : previous.list("trend"))
      if (point.s("day").compareTo(today.minusDays(29).toString()) >= 0
          && point.s("day").compareTo(date) < 0) trend.add(point);
    sample.with("day", date);
    trend.add(sample.only("day totalBytes rowCount"));
    return sample.with("trend", trend);
  }
}

package com.starops;

import static com.starops.J.*;
import static com.starops.StarRocks3322Adapter.*;

import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import java.util.stream.*;
import org.springframework.stereotype.Component;

@Component
class WorkloadControl {
  final Db db;
  final Settings cfg;
  final StarRocks3322Adapter sr;

  WorkloadControl(Db db, Settings cfg, StarRocks3322Adapter sr) {
    this.db = db;
    this.cfg = cfg;
    this.sr = sr;
  }

  J permit(String c, String id, String action) {
    check(
        cfg.execution() && !cfg.mock() && in(action, "RETRY_LOAD", "REFRESH_MV"), 422, "工作负载变更未启用");
    J r =
        db.need(
            """
select w.kind,w.db_name db,w.object_name name,w.label_name label,w.state_code state,w.detail_masked info,
s.engine_version build,s.seeds_json seeds,s.cluster_key clusterKey from workload w join sr_cluster s on w.cluster_id=s.id
where w.cluster_id=? and w.id=? and s.ops_enabled=1 and w.last_seen>=now(3)-interval 2 minute
""",
            c,
            id);
    boolean mv = action.equals("REFRESH_MV");
    valid(r.s("kind").equals("mv") == mv && r.s("build").matches("3[.]3[.]22[-+][a-zA-Z0-9.-]+"));
    String alias = "workload_" + c + "_" + id;
    Properties p = cfg.secret(alias);
    String seed = p.getProperty("seed", "");
    valid(cfg.allowed(seed) && parse("{\"v\":" + r.s("seeds") + "}").strings("v").contains(seed));
    for (String k : List.of("clusterKey", "db", "name", "build"))
      valid(r.s(k).equals(p.getProperty(k)));
    valid(
        action.equals(p.getProperty("action"))
            && Long.parseLong(p.getProperty("expiresMs", "0")) > now());
    String engineId = r.obj("info").s("jobId");
    valid(engineId.matches("[1-9][0-9]{0,18}") && engineId.equals(p.getProperty("jobId")));
    if (mv) valid(in(r.s("state"), "FAILED", "SUCCESS", "CANCELLED", "UNKNOWN"));
    else {
      valid(
          in(r.s("state"), "FAILED", "CANCELLED")
              && r.obj("info").s("type").equals("STREAM_LOAD")
              && r.s("label").equals(p.getProperty("label"))
              && p.getProperty("payloadSha256", "").matches("[0-9a-f]{64}")
              && p.getProperty("be", "").matches("[a-zA-Z0-9.-]+:[0-9]{1,5}"));
      valid(db.doc(c, "retry." + id).isEmpty());
    }
    return r.only("db name build clusterKey label")
        .with(
            "jobId",
            engineId,
            "action",
            action,
            "seed",
            seed,
            "alias",
            alias,
            "revision",
            p.getProperty("revision", "1"),
            "payloadSha256",
            p.getProperty("payloadSha256"),
            "be",
            p.getProperty("be"));
  }

  J approved(String c, String id, String action) {
    try {
      return permit(c, id, action);
    } catch (Exception e) {
      return j();
    }
  }

  static String status(List<J> rows) {
    if (rows.size() != 1) return "UNKNOWN";
    return switch (rows.getFirst().s("state")) {
      case "FINISHED", "SUCCESS" -> "VERIFIED";
      case "FAILED", "CANCELLED" -> "FAILED";
      case "PENDING", "RUNNING", "PREPARING", "PREPARED", "COMMITED", "LOADING", "MERGED" -> "WAIT";
      default -> "UNKNOWN";
    };
  }

  J invoke(J permit, J request) throws Exception {
    Properties p = cfg.secret(permit.s("alias"));
    String seed = permit.s("seed"),
        dbName = permit.s("db"),
        name = permit.s("name"),
        job = permit.s("jobId");
    String table = ident(dbName) + "." + ident(name);
    boolean mv = permit.s("action").equals("REFRESH_MV");
    try (var conn = sr.connect(seed, p)) {
      if (request.s("phase").equals("VERIFY_RESULT")) {
        String ref = request.s("remoteRef");
        valid(ref.matches("[A-Za-z0-9_-]{1,100}"));
        String select =
            mv
                ? "select state from information_schema.task_runs where query_id='"
                    + ref
                    + "' and task_name='mv-"
                    + job
                    + "'"
                : "select state from information_schema.stream_loads where db_name='"
                    + dbName
                    + "' and table_name='"
                    + name
                    + "' and label='"
                    + ref
                    + "'";
        return j("state", status(query(conn, select)), "ref", ref);
      }
      valid(request.s("phase").equals("SUBMIT"));
      if (mv) {
        var rows =
            query(
                conn,
                "select materialized_view_id,last_refresh_state from"
                    + " information_schema.materialized_views where table_schema='"
                    + dbName
                    + "' and table_name='"
                    + name
                    + "'");
        valid(
            rows.size() == 1
                && rows.getFirst().s("materialized_view_id").equals(job)
                && !in(
                    rows.getFirst().s("last_refresh_state"), "RUNNING", "PENDING", "REFRESHING"));
        var ack = query(conn, "REFRESH MATERIALIZED VIEW " + table + " WITH ASYNC MODE");
        valid(ack.size() == 1 && ack.getFirst().s("query_id").matches("[a-fA-F0-9-]{36}"));
        return j("state", "ACCEPTED", "ref", ack.getFirst().s("query_id"));
      }
      String label = "starops_" + request.s("cluster") + "_" + job;
      var prior =
          query(
              conn,
              "select db_name,table_name,label,state from information_schema.stream_loads where id="
                  + job);
      valid(
          prior.size() == 1
              && prior.getFirst().s("label").equals(permit.s("label"))
              && prior.getFirst().s("db_name").equals(dbName)
              && prior.getFirst().s("table_name").equals(name)
              && in(prior.getFirst().s("state"), "CANCELLED", "FAILED"));
      valid(
          query(
                  conn,
                  "select state from information_schema.stream_loads where label='" + label + "'")
              .isEmpty());
      String be = permit.s("be");
      String[] endpoint = be.split(":");
      valid(
          query(conn, "show backends").stream()
              .anyMatch(
                  r ->
                      r.b("alive")
                          && r.s("ip").equals(endpoint[0])
                          && r.s("httpport").equals(endpoint[1])));
      Path file = Path.of(cfg.secretDir()).resolve(permit.s("alias") + ".csv");
      valid(
          !Files.isSymbolicLink(file) && Files.isRegularFile(file) && Files.size(file) <= 16777216);
      byte[] data = Files.readAllBytes(file);
      valid(
          HexFormat.of()
              .formatHex(MessageDigest.getInstance("SHA-256").digest(data))
              .equals(permit.s("payloadSha256")));
      String auth =
          Base64.getEncoder()
              .encodeToString(
                  (p.getProperty("user") + ":" + p.getProperty("password"))
                      .getBytes(StandardCharsets.UTF_8));
      var req =
          HttpRequest.newBuilder(
                  URI.create("http://" + be + "/api/" + dbName + "/" + name + "/_stream_load"))
              .PUT(HttpRequest.BodyPublishers.ofByteArray(data))
              .timeout(Duration.ofSeconds(10))
              .expectContinue(true)
              .header("Authorization", "Basic " + auth)
              .header("column_separator", ",")
              .header("label", label)
              .build();
      var res = sr.http.send(req, HttpResponse.BodyHandlers.ofString());
      valid(res.statusCode() == 200 && parse(res.body()).s("Status").equals("Success"));
      return j("state", "ACCEPTED", "ref", label);
    }
  }
}

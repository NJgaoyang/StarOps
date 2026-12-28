package com.starops;

import java.sql.*;
import java.util.*;
import java.util.stream.Collectors;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import org.springframework.stereotype.Component;

/** V1–V7 stored UTC calendar fields. Only touch the known StarOps DATETIME columns. */
@Component
public class V8__Beijing_time extends BaseJavaMigration {
  private static final String FIELDS = """
      alert_eval_state first_hit_at recovery_since last_evaluated_at last_sample_at
      alert_event happened_at
      alert_incident first_at last_at closed_at
      alert_rule updated_at
      analysis_job lease_until created_at updated_at
      api_idempotency expires_at
      app_user locked_until created_at updated_at deleted_at
      audit_record happened_at
      auth_session last_seen created_at expires_at revoked_at
      capability checked_at expires_at
      cluster_guard lease_until updated_at
      collector_gap started_at ended_at recovered_at
      collector_state last_ok last_attempt next_due lease_until
      delivery_attempt started_at ended_at
      editor_history happened_at
      fleet_event happened
      fleet_job created expires
      grant_change_log changed_at
      inspection_run started_at finished_at
      io_event event_at observed_at
      latency_distribution bucket_at
      maintenance_window begins_at expires_at updated_at
      metric_baseline observed_at
      metric_point bucket_at
      notify_channel updated_at
      notify_outbox next_due lease_until created_at sent_at
      object_stat observed_at
      op_event happened_at
      op_identity_evidence observed_at
      op_preflight created_at expires_at used_at
      op_step started_at ended_at
      op_task lease_until created_at started_at ended_at next_due
      platform_document updated_at
      profile_snapshot captured_at expires_at
      query_event observed_at
      query_exec started_at finished_at last_seen archived_at
      query_node_link observed_at
      secret_binding rotated_at
      sql_archive expires_at
      sql_template first_seen last_seen
      sr_cluster created_at updated_at
      sr_node last_start last_heartbeat observed_at retired_at
      ssh_target tested_at
      ssh_test_ticket issued_at expires_at consumed_at
      storage_sample observed_at
      template_hour bucket_at
      user_cluster updated_at
      workload started_at finished_at last_seen
      """;

  // Update later keys first so the new key never collides with an unconverted sample.
  private static final Map<String, String> ORDER = Map.of(
      "metric_point", "bucket_at",
      "storage_sample", "observed_at",
      "latency_distribution", "bucket_at",
      "object_stat", "observed_at",
      "template_hour", "bucket_at");

  @Override
  public Integer getChecksum() {
    return FIELDS.hashCode();
  }

  @Override
  public void migrate(Context context) throws SQLException {
    convert(context.getConnection());
  }

  static void convert(Connection connection) throws SQLException {
    boolean autoCommit = connection.getAutoCommit();
    connection.setAutoCommit(false);
    try (Statement stmt = connection.createStatement()) {
      // V1 and V2 explicitly switched this pooled migration connection to UTC.
      stmt.execute("SET time_zone = '+08:00'");
      // MySQL records Flyway history separately. A retry after a crash must not add 8 hours again.
      try (ResultSet rs = stmt.executeQuery(
          "select 1 from platform_document where cluster_id=0 and doc_key='migration.beijing.v8' for update")) {
        if (rs.next()) {
          connection.commit();
          return;
        }
      }
      for (String line : FIELDS.lines().toList()) {
        String[] names = line.split(" ");
        String table = names[0];
        String assignments = Arrays.stream(names).skip(1)
            .map(name -> "`" + name + "`=`" + name + "` + interval 8 hour")
            .collect(Collectors.joining(","));
        String order = ORDER.containsKey(table) ? " order by " + ORDER.get(table) + " desc" : "";
        stmt.executeUpdate("update `" + table + "` set " + assignments + order);
      }
      stmt.executeUpdate("insert into platform_document values(0,'migration.beijing.v8',"
          + "json_object('zone','Asia/Shanghai'),now(3))");
      connection.commit();
    } catch (SQLException | RuntimeException e) {
      connection.rollback();
      throw e;
    } finally {
      connection.setAutoCommit(autoCommit);
    }
  }
}

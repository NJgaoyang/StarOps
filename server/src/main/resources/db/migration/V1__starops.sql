-- StarOps 1.3 · MySQL 8.4 · apply once to an empty dedicated schema through Flyway.
-- UTC DATETIME(3). No bootstrap password or live cluster. No DROP. No transaction around DDL.
SET NAMES utf8mb4;
SET time_zone = '+00:00';

CREATE TABLE app_user (
  id BIGINT NOT NULL AUTO_INCREMENT,
  login_name VARCHAR(64) NOT NULL,
  display_name VARCHAR(128) NOT NULL,
  password_hash VARCHAR(255) NOT NULL,
  role_code VARCHAR(16) NOT NULL,
  enabled TINYINT NOT NULL,
  auth_version BIGINT NOT NULL,
  must_change TINYINT NOT NULL,
  failed_count INT NOT NULL,
  locked_until DATETIME(3) NULL,
  created_at DATETIME(3) NOT NULL,
  updated_at DATETIME(3) NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_app_user_0 (login_name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='账号名写入前转小写，禁用与改权增加版本';

CREATE TABLE auth_session (
  token_hash BINARY(32) NOT NULL,
  csrf_hash BINARY(32) NOT NULL,
  user_id BIGINT NOT NULL,
  auth_version BIGINT NOT NULL,
  last_seen DATETIME(3) NOT NULL,
  created_at DATETIME(3) NOT NULL,
  expires_at DATETIME(3) NOT NULL,
  revoked_at DATETIME(3) NULL,
  PRIMARY KEY (token_hash),
  CONSTRAINT fk_auth_session_0 FOREIGN KEY (user_id) REFERENCES app_user (id),
  KEY ix_auth_session_1 (user_id,revoked_at),
  KEY ix_auth_session_2 (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='只存随机令牌摘要';

CREATE TABLE sr_cluster (
  id BIGINT NOT NULL AUTO_INCREMENT,
  cluster_key VARCHAR(64) NOT NULL,
  display_name VARCHAR(128) NOT NULL,
  environment_code VARCHAR(24) NOT NULL,
  deployment VARCHAR(32) NOT NULL,
  engine_cluster_id VARCHAR(96) NULL,
  engine_version VARCHAR(64) NULL,
  tz_name VARCHAR(64) NOT NULL,
  seeds_json JSON NOT NULL,
  metric_mode VARCHAR(24) NOT NULL,
  policy_json JSON NOT NULL,
  enabled TINYINT NOT NULL,
  ops_enabled TINYINT NOT NULL,
  config_version BIGINT NOT NULL,
  created_at DATETIME(3) NOT NULL,
  updated_at DATETIME(3) NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_sr_cluster_0 (cluster_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='外部集群与失联时的本地配置';

CREATE TABLE user_cluster (
  user_id BIGINT NOT NULL,
  cluster_id BIGINT NOT NULL,
  sql_scope_mode VARCHAR(24) NOT NULL,
  version_no BIGINT NOT NULL,
  updated_at DATETIME(3) NOT NULL,
  PRIMARY KEY (user_id,cluster_id),
  CONSTRAINT fk_user_cluster_0 FOREIGN KEY (user_id) REFERENCES app_user (id),
  CONSTRAINT fk_user_cluster_1 FOREIGN KEY (cluster_id) REFERENCES sr_cluster (id),
  KEY ix_user_cluster_2 (cluster_id,user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='未授权无记录，SQL 默认 NONE';

CREATE TABLE action_grant (
  user_id BIGINT NOT NULL,
  cluster_id BIGINT NOT NULL,
  action_code VARCHAR(72) NOT NULL,
  PRIMARY KEY (user_id,cluster_id,action_code),
  KEY ix_action_grant_0 (action_code,cluster_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='仅允许显式动作，不存通配符';

CREATE TABLE scope_entry (
  user_id BIGINT NOT NULL,
  cluster_id BIGINT NOT NULL,
  scope_kind VARCHAR(16) NOT NULL,
  scope_value VARCHAR(240) NOT NULL,
  PRIMARY KEY (user_id,cluster_id,scope_kind,scope_value)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='ACCOUNT 或 DB 精确值';

CREATE TABLE secret_binding (
  id BIGINT NOT NULL AUTO_INCREMENT,
  cluster_id BIGINT NOT NULL,
  purpose VARCHAR(32) NOT NULL,
  binding_name VARCHAR(96) NOT NULL,
  provider_ref VARCHAR(255) NOT NULL,
  version_no BIGINT NOT NULL,
  enabled TINYINT NOT NULL,
  rotated_at DATETIME(3) NULL,
  PRIMARY KEY (id),
  CONSTRAINT fk_secret_binding_0 FOREIGN KEY (cluster_id) REFERENCES sr_cluster (id),
  UNIQUE KEY uk_secret_binding_1 (cluster_id,purpose,binding_name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='服务端受控引用，不保存密钥内容';

CREATE TABLE sr_node (
  id BIGINT NOT NULL AUTO_INCREMENT,
  cluster_id BIGINT NOT NULL,
  node_key VARCHAR(180) NOT NULL,
  node_kind VARCHAR(12) NOT NULL,
  engine_id VARCHAR(128) NULL,
  host_name VARCHAR(255) NOT NULL,
  query_port INT NULL,
  http_port INT NOT NULL,
  service_port INT NOT NULL,
  role_code VARCHAR(24) NOT NULL,
  alive_state VARCHAR(24) NOT NULL,
  engine_version VARCHAR(64) NULL,
  last_start DATETIME(3) NULL,
  last_heartbeat DATETIME(3) NULL,
  journal_id BIGINT NULL,
  observed_at DATETIME(3) NOT NULL,
  facts_json JSON NOT NULL,
  retired_at DATETIME(3) NULL,
  version_no BIGINT NOT NULL,
  PRIMARY KEY (id),
  CONSTRAINT fk_sr_node_0 FOREIGN KEY (cluster_id) REFERENCES sr_cluster (id),
  UNIQUE KEY uk_sr_node_1 (cluster_id,node_key),
  KEY ix_sr_node_2 (cluster_id,node_kind,alive_state)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='稳定引擎身份，历史节点软下线';

CREATE TABLE ssh_target (
  id BIGINT NOT NULL AUTO_INCREMENT,
  cluster_id BIGINT NOT NULL,
  node_id BIGINT NOT NULL,
  ssh_host VARCHAR(255) NOT NULL,
  ssh_port INT NOT NULL,
  ssh_user VARCHAR(64) NOT NULL,
  auth_mode VARCHAR(24) NOT NULL,
  secret_id BIGINT NOT NULL,
  host_key_sha256 VARCHAR(128) NOT NULL,
  service_template VARCHAR(64) NOT NULL,
  install_dir VARCHAR(512) NOT NULL,
  timeout_sec INT NOT NULL,
  test_state VARCHAR(20) NOT NULL,
  tested_at DATETIME(3) NULL,
  enabled TINYINT NOT NULL,
  version_no BIGINT NOT NULL,
  PRIMARY KEY (id),
  CONSTRAINT fk_ssh_target_0 FOREIGN KEY (node_id) REFERENCES sr_node (id),
  CONSTRAINT fk_ssh_target_1 FOREIGN KEY (secret_id) REFERENCES secret_binding (id),
  UNIQUE KEY uk_ssh_target_2 (cluster_id,node_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='仅允许已核验主机与固定服务模板';

CREATE TABLE capability (
  cluster_id BIGINT NOT NULL,
  target_key VARCHAR(180) NOT NULL,
  feature_key VARCHAR(96) NOT NULL,
  result_code VARCHAR(24) NOT NULL,
  field_map JSON NULL,
  reason_code VARCHAR(64) NULL,
  checked_at DATETIME(3) NOT NULL,
  expires_at DATETIME(3) NOT NULL,
  PRIMARY KEY (cluster_id,target_key,feature_key),
  KEY ix_capability_0 (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='能力结果及证据，不存明文错误';

CREATE TABLE collector_state (
  cluster_id BIGINT NOT NULL,
  collector_key VARCHAR(48) NOT NULL,
  target_key VARCHAR(180) NOT NULL,
  cursor_json JSON NULL,
  last_ok DATETIME(3) NULL,
  last_attempt DATETIME(3) NULL,
  last_error VARCHAR(128) NULL,
  failure_count INT NOT NULL,
  next_due DATETIME(3) NOT NULL,
  lease_owner VARCHAR(96) NULL,
  lease_until DATETIME(3) NULL,
  epoch_no BIGINT NOT NULL,
  PRIMARY KEY (cluster_id,collector_key,target_key),
  KEY ix_collector_state_0 (next_due,lease_until)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='每来源一个游标，事务内随批次提交';

CREATE TABLE metric_series (
  id BIGINT NOT NULL AUTO_INCREMENT,
  cluster_id BIGINT NOT NULL,
  target_key VARCHAR(180) NOT NULL,
  metric_key VARCHAR(80) NOT NULL,
  labels_hash BINARY(32) NOT NULL,
  labels_json JSON NOT NULL,
  unit_code VARCHAR(24) NOT NULL,
  source_code VARCHAR(32) NOT NULL,
  semantics_rev INT NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_metric_series_0 (cluster_id,target_key,metric_key,labels_hash,semantics_rev)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='有限维度，cluster 全局用保留 target_key';

CREATE TABLE metric_point (
  series_id BIGINT NOT NULL,
  step_sec INT NOT NULL,
  bucket_at DATETIME(3) NOT NULL,
  value_avg DOUBLE NULL,
  value_min DOUBLE NULL,
  value_max DOUBLE NULL,
  value_last DOUBLE NULL,
  delta_sum DOUBLE NULL,
  valid_ms BIGINT NOT NULL,
  sample_count INT NOT NULL,
  quality VARCHAR(20) NOT NULL,
  PRIMARY KEY (series_id,step_sec,bucket_at),
  KEY ix_metric_point_0 (step_sec,bucket_at,series_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='短期桶和降采样桶，缺失不写零';

CREATE TABLE object_stat (
  id BIGINT NOT NULL AUTO_INCREMENT,
  cluster_id BIGINT NOT NULL,
  obj_hash BINARY(32) NOT NULL,
  db_name VARCHAR(192) NOT NULL,
  table_name VARCHAR(192) NOT NULL,
  partition_name VARCHAR(192) NULL,
  observed_at DATETIME(3) NOT NULL,
  data_bytes BIGINT NULL,
  replica_bytes BIGINT NULL,
  rows_est BIGINT NULL,
  extra_json JSON NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_object_stat_0 (cluster_id,obj_hash,observed_at),
  KEY ix_object_stat_1 (cluster_id,db_name,table_name,observed_at),
  KEY ix_object_stat_2 (observed_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='库表分区容量快照';

CREATE TABLE sql_template (
  id BIGINT NOT NULL AUTO_INCREMENT,
  cluster_id BIGINT NOT NULL,
  digest_hash BINARY(32) NOT NULL,
  digest_source VARCHAR(32) NOT NULL,
  normalizer_ver INT NOT NULL,
  normalized_sql TEXT NULL,
  first_seen DATETIME(3) NOT NULL,
  last_seen DATETIME(3) NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_sql_template_0 (cluster_id,digest_hash,digest_source,normalizer_ver)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='引擎摘要与本地版本分开';

CREATE TABLE query_exec (
  id BIGINT NOT NULL AUTO_INCREMENT,
  cluster_id BIGINT NOT NULL,
  exec_key BINARY(32) NOT NULL,
  query_id VARCHAR(128) NULL,
  stmt_id VARCHAR(96) NULL,
  fe_node_id BIGINT NULL,
  connection_id BIGINT NULL,
  template_id BIGINT NULL,
  account_name VARCHAR(160) NULL,
  db_name VARCHAR(192) NULL,
  scope_verified TINYINT NOT NULL,
  resource_group VARCHAR(128) NULL,
  client_mask VARCHAR(96) NULL,
  origin_label VARCHAR(160) NULL,
  state_code VARCHAR(24) NOT NULL,
  started_at DATETIME(3) NULL,
  finished_at DATETIME(3) NULL,
  duration_ms BIGINT NULL,
  queue_ms BIGINT NULL,
  plan_ms BIGINT NULL,
  cpu_ns BIGINT NULL,
  peak_mem_bytes BIGINT NULL,
  scan_bytes BIGINT NULL,
  scan_rows BIGINT NULL,
  return_rows BIGINT NULL,
  exchange_bytes BIGINT NULL,
  sql_masked TEXT NULL,
  raw_secret_ref VARCHAR(255) NULL,
  error_code VARCHAR(96) NULL,
  error_masked TEXT NULL,
  source_flags JSON NOT NULL,
  time_basis JSON NOT NULL,
  last_seen DATETIME(3) NOT NULL,
  archived_at DATETIME(3) NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_query_exec_0 (cluster_id,exec_key),
  KEY ix_query_exec_1 (cluster_id,query_id),
  KEY ix_query_exec_2 (cluster_id,started_at,id),
  KEY ix_query_exec_3 (cluster_id,state_code,started_at,id),
  KEY ix_query_exec_4 (cluster_id,account_name,started_at,id),
  KEY ix_query_exec_5 (cluster_id,db_name,started_at,id),
  KEY ix_query_exec_6 (cluster_id,template_id,started_at,id),
  KEY ix_query_exec_7 (last_seen)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='仅热明细和诊断样本，按集群与稳定键合并';

CREATE TABLE query_event (
  id BIGINT NOT NULL AUTO_INCREMENT,
  cluster_id BIGINT NOT NULL,
  source_key BINARY(32) NOT NULL,
  execution_id BIGINT NULL,
  event_kind VARCHAR(24) NOT NULL,
  observed_at DATETIME(3) NOT NULL,
  sanitized_json JSON NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_query_event_0 (cluster_id,source_key),
  KEY ix_query_event_1 (execution_id,observed_at),
  KEY ix_query_event_2 (observed_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='未关联事件和运行状态变化，源键去重';

CREATE TABLE template_hour (
  cluster_id BIGINT NOT NULL,
  template_id BIGINT NOT NULL,
  account_name VARCHAR(160) NOT NULL,
  db_name VARCHAR(192) NOT NULL,
  scope_verified TINYINT NOT NULL,
  bucket_at DATETIME(3) NOT NULL,
  status_code VARCHAR(24) NOT NULL,
  exec_count BIGINT NOT NULL,
  duration_sum_ms BIGINT NOT NULL,
  max_ms BIGINT NOT NULL,
  profile_count BIGINT NOT NULL,
  hist_json JSON NOT NULL,
  PRIMARY KEY (cluster_id,template_id,bucket_at,account_name,db_name,scope_verified,status_code),
  KEY ix_template_hour_0 (cluster_id,bucket_at),
  KEY ix_template_hour_1 (template_id,bucket_at),
  KEY ix_template_hour_2 (bucket_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='先按授权维度分桶，直方图可合并';

CREATE TABLE profile_snapshot (
  id BIGINT NOT NULL AUTO_INCREMENT,
  cluster_id BIGINT NOT NULL,
  execution_id BIGINT NOT NULL,
  sample_key BINARY(32) NOT NULL,
  source_code VARCHAR(32) NOT NULL,
  state_code VARCHAR(24) NOT NULL,
  captured_at DATETIME(3) NOT NULL,
  parser_ver VARCHAR(32) NOT NULL,
  graph_json JSON NULL,
  raw_cipher LONGBLOB NULL,
  key_ref VARCHAR(255) NULL,
  size_bytes BIGINT NOT NULL,
  expires_at DATETIME(3) NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_profile_snapshot_0 (cluster_id,execution_id,sample_key),
  KEY ix_profile_snapshot_1 (execution_id,captured_at),
  KEY ix_profile_snapshot_2 (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='压缩加密样本或不可用原因';

CREATE TABLE analysis_job (
  id BIGINT NOT NULL AUTO_INCREMENT,
  cluster_id BIGINT NOT NULL,
  execution_id BIGINT NOT NULL,
  requested_by BIGINT NOT NULL,
  evidence_hash BINARY(32) NOT NULL,
  rules_ver VARCHAR(32) NOT NULL,
  job_status VARCHAR(24) NOT NULL,
  result_json JSON NULL,
  lease_until DATETIME(3) NULL,
  lease_owner VARCHAR(96) NULL,
  epoch_no BIGINT NOT NULL,
  attempts INT NOT NULL,
  created_at DATETIME(3) NOT NULL,
  updated_at DATETIME(3) NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_analysis_job_0 (cluster_id,execution_id,evidence_hash,rules_ver),
  KEY ix_analysis_job_1 (job_status,lease_until)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='按证据、规则版本和执行去重';

CREATE TABLE workload (
  id BIGINT NOT NULL AUTO_INCREMENT,
  cluster_id BIGINT NOT NULL,
  kind VARCHAR(32) NOT NULL,
  external_key BINARY(32) NOT NULL,
  db_name VARCHAR(192) NOT NULL,
  object_name VARCHAR(255) NOT NULL,
  label_name VARCHAR(240) NULL,
  state_code VARCHAR(32) NOT NULL,
  started_at DATETIME(3) NULL,
  finished_at DATETIME(3) NULL,
  loaded_rows BIGINT NULL,
  loaded_bytes BIGINT NULL,
  detail_masked JSON NOT NULL,
  definition_ref VARCHAR(255) NULL,
  last_seen DATETIME(3) NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_workload_0 (cluster_id,kind,external_key),
  KEY ix_workload_1 (cluster_id,kind,state_code,last_seen),
  KEY ix_workload_2 (last_seen)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='导入、物化视图及其运行实例';

CREATE TABLE io_event (
  id BIGINT NOT NULL AUTO_INCREMENT,
  cluster_id BIGINT NOT NULL,
  event_key BINARY(32) NOT NULL,
  source_key VARCHAR(48) NOT NULL,
  kind VARCHAR(32) NOT NULL,
  event_at DATETIME(3) NOT NULL,
  txn_key VARCHAR(180) NULL,
  amount_bytes BIGINT NULL,
  outcome VARCHAR(24) NOT NULL,
  observed_at DATETIME(3) NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_io_event_0 (cluster_id,event_key),
  KEY ix_io_event_1 (cluster_id,kind,event_at),
  KEY ix_io_event_2 (observed_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='写入请求和成功批次事实，同源重放去重';

CREATE TABLE alert_rule (
  id BIGINT NOT NULL AUTO_INCREMENT,
  cluster_id BIGINT NOT NULL,
  rule_key VARCHAR(96) NOT NULL,
  title VARCHAR(160) NOT NULL,
  severity VARCHAR(20) NOT NULL,
  enabled TINYINT NOT NULL,
  rule_json JSON NOT NULL,
  version_no BIGINT NOT NULL,
  updated_by BIGINT NOT NULL,
  updated_at DATETIME(3) NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_alert_rule_0 (cluster_id,rule_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='按集群管理阈值与持续时间';

CREATE TABLE alert_incident (
  id BIGINT NOT NULL AUTO_INCREMENT,
  cluster_id BIGINT NOT NULL,
  rule_id BIGINT NOT NULL,
  object_key VARCHAR(192) NOT NULL,
  active_key BINARY(32) NULL,
  severity VARCHAR(20) NOT NULL,
  state_code VARCHAR(24) NOT NULL,
  title VARCHAR(240) NOT NULL,
  evidence_json JSON NOT NULL,
  first_at DATETIME(3) NOT NULL,
  last_at DATETIME(3) NOT NULL,
  closed_at DATETIME(3) NULL,
  version_no BIGINT NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_alert_incident_0 (cluster_id,active_key),
  KEY ix_alert_incident_1 (cluster_id,state_code,last_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='活动键存在时唯一，关闭后置空';

CREATE TABLE alert_event (
  id BIGINT NOT NULL AUTO_INCREMENT,
  cluster_id BIGINT NOT NULL,
  incident_id BIGINT NOT NULL,
  event_kind VARCHAR(32) NOT NULL,
  actor_id BIGINT NULL,
  reason_masked VARCHAR(512) NULL,
  happened_at DATETIME(3) NOT NULL,
  PRIMARY KEY (id),
  KEY ix_alert_event_0 (incident_id,happened_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='告警流转历史';

CREATE TABLE inspection_run (
  id BIGINT NOT NULL AUTO_INCREMENT,
  cluster_id BIGINT NOT NULL,
  started_by BIGINT NULL,
  started_at DATETIME(3) NOT NULL,
  finished_at DATETIME(3) NULL,
  state_code VARCHAR(24) NOT NULL,
  results_json JSON NULL,
  PRIMARY KEY (id),
  KEY ix_inspection_run_0 (cluster_id,started_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='巡检项目及证据快照';

CREATE TABLE notify_channel (
  id BIGINT NOT NULL AUTO_INCREMENT,
  cluster_id BIGINT NOT NULL,
  channel_key VARCHAR(64) NOT NULL,
  provider VARCHAR(32) NOT NULL,
  enabled TINYINT NOT NULL,
  secret_id BIGINT NOT NULL,
  settings_json JSON NOT NULL,
  version_no BIGINT NOT NULL,
  updated_at DATETIME(3) NOT NULL,
  PRIMARY KEY (id),
  CONSTRAINT fk_notify_channel_0 FOREIGN KEY (secret_id) REFERENCES secret_binding (id),
  UNIQUE KEY uk_notify_channel_1 (cluster_id,channel_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='钉钉配置，群标识与密钥引用分离';

CREATE TABLE notify_outbox (
  id BIGINT NOT NULL AUTO_INCREMENT,
  cluster_id BIGINT NOT NULL,
  channel_id BIGINT NULL,
  dedup_key BINARY(32) NOT NULL,
  source_type VARCHAR(24) NOT NULL,
  source_key VARCHAR(128) NOT NULL,
  payload_masked JSON NOT NULL,
  state_code VARCHAR(24) NOT NULL,
  attempts INT NOT NULL,
  next_due DATETIME(3) NOT NULL,
  lease_until DATETIME(3) NULL,
  lease_owner VARCHAR(96) NULL,
  epoch_no BIGINT NOT NULL,
  last_error VARCHAR(128) NULL,
  remote_id VARCHAR(180) NULL,
  created_at DATETIME(3) NOT NULL,
  sent_at DATETIME(3) NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_notify_outbox_0 (cluster_id,dedup_key),
  KEY ix_notify_outbox_1 (state_code,next_due,lease_until),
  KEY ix_notify_outbox_2 (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='事务消息与投递回执';

CREATE TABLE op_preflight (
  id BIGINT NOT NULL AUTO_INCREMENT,
  cluster_id BIGINT NOT NULL,
  actor_id BIGINT NOT NULL,
  action_code VARCHAR(48) NOT NULL,
  input_hash BINARY(32) NOT NULL,
  request_json JSON NOT NULL,
  snapshot_hash BINARY(32) NOT NULL,
  checks_json JSON NOT NULL,
  plan_json JSON NOT NULL,
  verdict VARCHAR(24) NOT NULL,
  created_at DATETIME(3) NOT NULL,
  expires_at DATETIME(3) NOT NULL,
  used_at DATETIME(3) NULL,
  PRIMARY KEY (id),
  KEY ix_op_preflight_0 (cluster_id,actor_id,created_at),
  KEY ix_op_preflight_1 (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='一次性短期预检凭证';

CREATE TABLE op_task (
  id BIGINT NOT NULL AUTO_INCREMENT,
  cluster_id BIGINT NOT NULL,
  actor_id BIGINT NOT NULL,
  preflight_id BIGINT NOT NULL,
  idem_key VARCHAR(96) NOT NULL,
  request_hash BINARY(32) NOT NULL,
  task_kind VARCHAR(48) NOT NULL,
  state_code VARCHAR(32) NOT NULL,
  desired_state VARCHAR(24) NOT NULL,
  params_json JSON NOT NULL,
  total_steps INT NOT NULL,
  completed_steps INT NOT NULL,
  current_seq INT NOT NULL,
  last_event_no BIGINT NOT NULL,
  epoch_no BIGINT NOT NULL,
  lease_owner VARCHAR(96) NULL,
  lease_until DATETIME(3) NULL,
  version_no BIGINT NOT NULL,
  created_at DATETIME(3) NOT NULL,
  started_at DATETIME(3) NULL,
  ended_at DATETIME(3) NULL,
  failure_code VARCHAR(96) NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_op_task_0 (cluster_id,actor_id,idem_key),
  UNIQUE KEY uk_op_task_1 (preflight_id),
  KEY ix_op_task_2 (cluster_id,created_at),
  KEY ix_op_task_3 (state_code,lease_until)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='集群维护和受控变更的任务主表';

CREATE TABLE cluster_guard (
  cluster_id BIGINT NOT NULL,
  task_id BIGINT NULL,
  epoch_no BIGINT NOT NULL,
  lease_owner VARCHAR(96) NULL,
  lease_until DATETIME(3) NULL,
  guard_state VARCHAR(24) NOT NULL,
  updated_at DATETIME(3) NOT NULL,
  PRIMARY KEY (cluster_id),
  UNIQUE KEY uk_cluster_guard_0 (task_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='集群独占，过期须对账，不自动释放';

CREATE TABLE op_step (
  id BIGINT NOT NULL AUTO_INCREMENT,
  cluster_id BIGINT NOT NULL,
  task_id BIGINT NOT NULL,
  seq_no INT NOT NULL,
  attempt_no INT NOT NULL,
  node_id BIGINT NULL,
  action_code VARCHAR(48) NOT NULL,
  state_code VARCHAR(32) NOT NULL,
  dispatch_key VARCHAR(96) NOT NULL,
  command_hash BINARY(32) NULL,
  before_json JSON NULL,
  after_json JSON NULL,
  epoch_no BIGINT NOT NULL,
  started_at DATETIME(3) NULL,
  ended_at DATETIME(3) NULL,
  error_code VARCHAR(96) NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_op_step_0 (task_id,seq_no,attempt_no),
  UNIQUE KEY uk_op_step_1 (dispatch_key),
  KEY ix_op_step_2 (cluster_id,node_id,state_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='每次重试新记录，保留原结果';

CREATE TABLE op_event (
  cluster_id BIGINT NOT NULL,
  task_id BIGINT NOT NULL,
  event_no BIGINT NOT NULL,
  step_id BIGINT NULL,
  level_code VARCHAR(12) NOT NULL,
  event_type VARCHAR(32) NOT NULL,
  message_masked VARCHAR(1200) NOT NULL,
  happened_at DATETIME(3) NOT NULL,
  PRIMARY KEY (task_id,event_no),
  KEY ix_op_event_0 (happened_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='持久化事件，SSE 断线从序列续读';

CREATE TABLE api_idempotency (
  actor_id BIGINT NOT NULL,
  scope_key VARCHAR(96) NOT NULL,
  idem_key VARCHAR(96) NOT NULL,
  request_hash BINARY(32) NOT NULL,
  result_ref VARCHAR(180) NULL,
  state_code VARCHAR(24) NOT NULL,
  expires_at DATETIME(3) NOT NULL,
  PRIMARY KEY (actor_id,scope_key,idem_key),
  KEY ix_api_idempotency_0 (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='控制动作与敏感写入幂等，保存资源引用';

CREATE TABLE audit_record (
  id BIGINT NOT NULL AUTO_INCREMENT,
  cluster_id BIGINT NULL,
  actor_id BIGINT NULL,
  actor_name VARCHAR(96) NOT NULL,
  request_id VARCHAR(64) NOT NULL,
  action_code VARCHAR(72) NOT NULL,
  target_key VARCHAR(255) NOT NULL,
  outcome VARCHAR(24) NOT NULL,
  client_mask VARCHAR(96) NULL,
  detail_json JSON NULL,
  happened_at DATETIME(3) NOT NULL,
  PRIMARY KEY (id),
  KEY ix_audit_record_0 (cluster_id,happened_at,id),
  KEY ix_audit_record_1 (actor_id,happened_at),
  KEY ix_audit_record_2 (request_id),
  KEY ix_audit_record_3 (happened_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='脱敏操作审计，仅追加，清理由独立账户执行';

-- Grants must disappear if their parent assignment is removed.

ALTER TABLE action_grant ADD CONSTRAINT fk_action_grant_grant FOREIGN KEY (user_id,cluster_id) REFERENCES user_cluster(user_id,cluster_id) ON DELETE CASCADE;

ALTER TABLE scope_entry ADD CONSTRAINT fk_scope_entry_grant FOREIGN KEY (user_id,cluster_id) REFERENCES user_cluster(user_id,cluster_id) ON DELETE CASCADE;

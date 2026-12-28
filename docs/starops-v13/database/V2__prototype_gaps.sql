-- 1.3.1 | run only after V1, MySQL 8.4. No production accounts or service commands.
SET NAMES utf8mb4;
SET time_zone = '+00:00';

ALTER TABLE app_user ADD COLUMN deleted_at DATETIME(3) NULL;
ALTER TABLE sr_cluster ADD COLUMN threshold_version BIGINT NOT NULL DEFAULT 0;
ALTER TABLE sr_node ADD COLUMN approval_state VARCHAR(20) NOT NULL DEFAULT 'PENDING',
  ADD COLUMN approval_ref VARCHAR(180) NULL;
ALTER TABLE alert_incident ADD COLUMN trigger_rule_version BIGINT NULL;
ALTER TABLE op_task ADD COLUMN next_due DATETIME(3) NULL,
  ADD COLUMN failure_stage VARCHAR(48) NULL, ADD KEY ix_task_dispatch (state_code,next_due,id);
ALTER TABLE op_preflight ADD COLUMN auth_version BIGINT NULL,
  ADD COLUMN config_version BIGINT NULL, ADD COLUMN plan_hash BINARY(32) NULL,
  ADD COLUMN resume_task_id BIGINT NULL, ADD COLUMN maintenance_window_id BIGINT NULL;
ALTER TABLE query_exec ADD COLUMN row_version BIGINT NOT NULL DEFAULT 0,
  ADD KEY ix_query_duration (cluster_id,state_code,duration_ms,id);
ALTER TABLE metric_point ADD COLUMN expected_ms BIGINT NULL;
ALTER TABLE notify_channel ADD COLUMN display_name VARCHAR(128) NULL;

CREATE TABLE query_node_link (
  cluster_id BIGINT NOT NULL,
  execution_id BIGINT NOT NULL,
  node_id BIGINT NOT NULL,
  relation_code VARCHAR(24) NOT NULL,
  evidence_source VARCHAR(48) NOT NULL,
  observed_at DATETIME(3) NOT NULL,
  PRIMARY KEY (cluster_id,execution_id,node_id,relation_code),
  KEY ix_query_node_link_0 (cluster_id,node_id,observed_at),
  KEY ix_query_node_link_1 (execution_id,observed_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='确认的 FE 协调与 BE 参与关系，禁止根据同一时间推断';

CREATE TABLE storage_sample (
  cluster_id BIGINT NOT NULL,
  target_key VARCHAR(180) NOT NULL,
  observed_at DATETIME(3) NOT NULL,
  total_bytes BIGINT NULL,
  used_bytes BIGINT NULL,
  free_bytes BIGINT NULL,
  data_bytes BIGINT NULL,
  index_bytes BIGINT NULL,
  other_bytes BIGINT NULL,
  quality VARCHAR(20) NOT NULL,
  topology_hash BINARY(32) NOT NULL,
  source_name VARCHAR(48) NOT NULL,
  PRIMARY KEY (cluster_id,target_key,observed_at),
  KEY ix_storage_sample_0 (observed_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='物理容量及分类快照，目标键区分集群与挂载点';

CREATE TABLE metric_baseline (
  series_id BIGINT NOT NULL,
  observed_at DATETIME(3) NOT NULL,
  counter_value VARCHAR(64) NOT NULL,
  source_generation VARCHAR(128) NOT NULL,
  collector_epoch BIGINT NOT NULL,
  PRIMARY KEY (series_id),
  KEY ix_metric_baseline_0 (observed_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='计数器上次成功原值与进程代次，避免重启后错误求差';

CREATE TABLE collector_gap (
  id BIGINT NOT NULL AUTO_INCREMENT,
  cluster_id BIGINT NOT NULL,
  collector_key VARCHAR(48) NOT NULL,
  target_key VARCHAR(180) NOT NULL,
  started_at DATETIME(3) NOT NULL,
  ended_at DATETIME(3) NULL,
  reason_code VARCHAR(64) NOT NULL,
  status_code VARCHAR(20) NOT NULL,
  recovered_at DATETIME(3) NULL,
  PRIMARY KEY (id),
  KEY ix_collector_gap_0 (cluster_id,collector_key,started_at),
  KEY ix_collector_gap_1 (cluster_id,status_code,started_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='缺口、回补与保留边界';

CREATE TABLE ssh_test_ticket (
  token_hash BINARY(32) NOT NULL,
  cluster_id BIGINT NOT NULL,
  actor_id BIGINT NOT NULL,
  node_id BIGINT NOT NULL,
  draft_hash BINARY(32) NOT NULL,
  node_version BIGINT NOT NULL,
  secret_version BIGINT NOT NULL,
  host_key_sha256 VARCHAR(128) NOT NULL,
  issued_at DATETIME(3) NOT NULL,
  expires_at DATETIME(3) NOT NULL,
  consumed_at DATETIME(3) NULL,
  PRIMARY KEY (token_hash),
  KEY ix_ssh_test_ticket_0 (cluster_id,node_id,expires_at),
  KEY ix_ssh_test_ticket_1 (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='逐机一次性测试凭证，仅存摘要，配置和凭据版本绑定';

CREATE TABLE maintenance_window (
  id BIGINT NOT NULL AUTO_INCREMENT,
  cluster_id BIGINT NOT NULL,
  external_ref VARCHAR(128) NOT NULL,
  actor_id BIGINT NOT NULL,
  allowed_json JSON NOT NULL,
  begins_at DATETIME(3) NOT NULL,
  expires_at DATETIME(3) NOT NULL,
  approval_state VARCHAR(24) NOT NULL,
  approved_by VARCHAR(96) NOT NULL,
  revision_no BIGINT NOT NULL,
  updated_at DATETIME(3) NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_maintenance_window_0 (cluster_id,external_ref),
  KEY ix_maintenance_window_1 (cluster_id,approval_state,begins_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='受控维护窗口与授权来源，不接受浏览器直接创建';

CREATE TABLE op_identity_evidence (
  id BIGINT NOT NULL AUTO_INCREMENT,
  cluster_id BIGINT NOT NULL,
  task_id BIGINT NOT NULL,
  step_id BIGINT NOT NULL,
  epoch_no BIGINT NOT NULL,
  dispatch_key VARCHAR(96) NOT NULL,
  event_key BINARY(32) NOT NULL,
  evidence_kind VARCHAR(32) NOT NULL,
  evidence_masked JSON NOT NULL,
  observed_at DATETIME(3) NOT NULL,
  actor_id BIGINT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_op_identity_evidence_0 (cluster_id,event_key),
  KEY ix_op_identity_evidence_1 (task_id,step_id,observed_at),
  KEY ix_op_identity_evidence_2 (dispatch_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='重试和接管时关联远端回执与对账依据';

CREATE TABLE delivery_attempt (
  id BIGINT NOT NULL AUTO_INCREMENT,
  cluster_id BIGINT NOT NULL,
  outbox_id BIGINT NOT NULL,
  attempt_no INT NOT NULL,
  state_code VARCHAR(20) NOT NULL,
  remote_code VARCHAR(64) NULL,
  error_masked VARCHAR(512) NULL,
  started_at DATETIME(3) NOT NULL,
  ended_at DATETIME(3) NULL,
  epoch_no BIGINT NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_delivery_attempt_0 (outbox_id,attempt_no),
  KEY ix_delivery_attempt_1 (cluster_id,started_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='逐次记录通知尝试，不保存签名和密钥';

CREATE TABLE alert_eval_state (
  cluster_id BIGINT NOT NULL,
  rule_id BIGINT NOT NULL,
  object_hash BINARY(32) NOT NULL,
  rule_version BIGINT NOT NULL,
  first_hit_at DATETIME(3) NULL,
  recovery_since DATETIME(3) NULL,
  last_evaluated_at DATETIME(3) NOT NULL,
  state_code VARCHAR(24) NOT NULL,
  last_sample_at DATETIME(3) NULL,
  state_version BIGINT NOT NULL,
  PRIMARY KEY (cluster_id,rule_id,object_hash),
  KEY ix_alert_eval_state_0 (last_evaluated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='持续触发、恢复与未知覆盖状态';

CREATE TABLE grant_change_log (
  id BIGINT NOT NULL AUTO_INCREMENT,
  cluster_id BIGINT NOT NULL,
  user_id BIGINT NOT NULL,
  actor_id BIGINT NOT NULL,
  prior_version BIGINT NOT NULL,
  new_version BIGINT NOT NULL,
  changed_at DATETIME(3) NOT NULL,
  diff_masked JSON NOT NULL,
  request_id VARCHAR(64) NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_grant_change_log_0 (cluster_id,user_id,new_version),
  KEY ix_grant_change_log_1 (changed_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='授权历史差异，禁止保存原始敏感数据';

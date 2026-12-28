ALTER TABLE collector_state ADD COLUMN total_errors BIGINT NOT NULL DEFAULT 0;
-- Old counts mixed missing prerequisites and real failures. Start new counters at upgrade.
UPDATE collector_state SET failure_count=0;
CREATE TABLE editor_history (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
 cluster_id BIGINT NOT NULL, actor_id BIGINT NOT NULL, happened_at DATETIME(3) NOT NULL,
 summary VARCHAR(4096) NOT NULL, elapsed_ms BIGINT NOT NULL, row_count INT NOT NULL,
 status VARCHAR(24) NOT NULL, query_id VARCHAR(128),
 KEY ix_editor_history(cluster_id,actor_id,happened_at)
) ENGINE=InnoDB;

-- Invalidate only credentials and approvals that must not survive a change in execution semantics.
UPDATE auth_session SET revoked_at=UTC_TIMESTAMP(3) WHERE revoked_at IS NULL;
UPDATE op_preflight SET expires_at=UTC_TIMESTAMP(3) WHERE used_at IS NULL AND expires_at>UTC_TIMESTAMP(3);
UPDATE sr_node SET approval_state='PENDING', approval_ref=NULL, version_no=version_no+1
 WHERE approval_state='APPROVED' AND cluster_id IN (SELECT id FROM sr_cluster WHERE environment_code<>'MOCK');
DELETE FROM ssh_test_ticket;
CREATE TABLE sql_archive (
 cluster_id BIGINT NOT NULL, execution_id BIGINT NOT NULL, key_version VARCHAR(64) NOT NULL,
 nonce BINARY(12) NOT NULL, ciphertext MEDIUMBLOB NOT NULL, expires_at DATETIME(3) NOT NULL,
 PRIMARY KEY(cluster_id,execution_id), KEY ix_sql_archive_expiry(expires_at)
) ENGINE=InnoDB;
CREATE TABLE latency_distribution (
 cluster_id BIGINT NOT NULL, bucket_at DATETIME(3) NOT NULL, fe_set BINARY(32) NOT NULL,
 samples BIGINT NOT NULL, distribution JSON NOT NULL,
 PRIMARY KEY(cluster_id,bucket_at)
) ENGINE=InnoDB;

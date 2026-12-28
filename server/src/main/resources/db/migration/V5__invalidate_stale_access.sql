-- New identity checks apply to existing hosts too. Preserve task and approval history.
UPDATE auth_session SET revoked_at=UTC_TIMESTAMP(3) WHERE revoked_at IS NULL;
UPDATE op_preflight SET expires_at=UTC_TIMESTAMP(3) WHERE used_at IS NULL AND expires_at>UTC_TIMESTAMP(3);
UPDATE sr_node SET approval_state='PENDING', approval_ref=NULL, version_no=version_no+1
 WHERE approval_state='APPROVED' AND cluster_id IN (SELECT id FROM sr_cluster WHERE environment_code<>'MOCK');
UPDATE ssh_target t JOIN sr_node n ON n.id=t.node_id
 SET t.enabled=0,t.test_state='STALE',t.version_no=t.version_no+1
 WHERE t.enabled=1 AND (n.retired_at IS NOT NULL OR n.approval_state<>'APPROVED');
DELETE FROM ssh_test_ticket;

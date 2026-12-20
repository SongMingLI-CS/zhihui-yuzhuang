-- V7 invalidates older sessions. Grant only SELECT on this view to the AI runtime.
ALTER TABLE t_user ADD COLUMN security_revision BIGINT NOT NULL DEFAULT 0;
CREATE VIEW v_active_session AS
SELECT u.id AS user_id, u.username, u.tenant_id, u.role, u.security_revision, u.must_change_password
FROM t_user u
JOIN t_tenant t ON t.tenant_id = u.tenant_id
WHERE u.status = 'ACTIVE' AND t.status = 'ACTIVE';

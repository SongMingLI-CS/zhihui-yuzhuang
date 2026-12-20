-- No account, tenant, raw JWT or signing material. AI needs SELECT only.
-- Keep this table across rollbacks until all older sessions have been invalidated.
CREATE TABLE t_revoked_session (
    fingerprint VARCHAR(64) PRIMARY KEY,
    expires_at_epoch BIGINT NOT NULL
);
CREATE INDEX idx_revoked_session_expiry ON t_revoked_session(expires_at_epoch);

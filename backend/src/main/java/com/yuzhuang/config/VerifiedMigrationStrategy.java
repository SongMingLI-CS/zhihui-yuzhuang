package com.yuzhuang.config;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationState;
import org.springframework.boot.autoconfigure.flyway.FlywayMigrationStrategy;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.SQLException;

/** Stop initialization before serving requests on an unknown or damaged PostgreSQL schema. */
@Component
public final class VerifiedMigrationStrategy implements FlywayMigrationStrategy {
    private static final int LAST_VERSION = 10;
    private final DataSource runtime;

    public VerifiedMigrationStrategy(DataSource runtime) {
        this.runtime = runtime;
    }

    @Override
    public void migrate(Flyway flyway) {
        var config = flyway.getConfiguration();
        if (config.isBaselineOnMigrate() || !config.isValidateOnMigrate() || !config.isCleanDisabled()
                || config.isOutOfOrder() || !"flyway_schema_history".equals(config.getTable())
                || (config.getDefaultSchema() != null && !"public".equals(config.getDefaultSchema()))
                || java.util.Arrays.stream(config.getSchemas()).anyMatch(name -> !"public".equals(name))) {
            throw new IllegalStateException("Unsafe migration settings");
        }
        Target expected = targetOf(runtime);
        if (!expected.equals(targetOf(config.getDataSource()))) {
            throw new IllegalStateException("Migration and application database targets differ");
        }
        // Flyway may accept future successful migrations by default. Reject these before any upgrade.
        requirePlan(flyway.info().all(), false);
        flyway.migrate();
        flyway.validate();
        requirePlan(flyway.info().all(), true);
        if (!expected.equals(targetOf(runtime)) || !expected.equals(targetOf(config.getDataSource()))) {
            throw new IllegalStateException("Database target changed during initialization");
        }
        verifyRuntimeSchema();
    }

    private record Target(String database, long oid, String address, int port, java.time.Instant start) {
    }

    private static Target targetOf(DataSource pool) {
        // Keep the comparison local and ephemeral. Never include a database name or URL in errors.
        try (var connection = pool.getConnection(); var stmt = connection.createStatement()) {
            stmt.setQueryTimeout(10);
            try (var row = stmt.executeQuery("""
                    SELECT current_database(), oid, inet_server_addr()::text, inet_server_port(),
                           pg_postmaster_start_time(), current_schema()
                    FROM pg_catalog.pg_database WHERE datname = current_database()
                    """)) {
                if (!row.next() || row.getString(3) == null || !"public".equals(row.getString(6))) {
                    throw new IllegalStateException("Unsupported migration target");
                }
                return new Target(row.getString(1), row.getLong(2), row.getString(3), row.getInt(4),
                        row.getTimestamp(5).toInstant());
            }
        } catch (SQLException error) {
            throw new IllegalStateException("Cannot identify database target, SQL state " + error.getSQLState());
        }
    }

    static void requirePlan(MigrationInfo[] plan, boolean complete) {
        if (plan.length != LAST_VERSION) {
            throw new IllegalStateException("Unexpected migration inventory");
        }
        boolean pending = false;
        for (int i = 0; i < plan.length; i++) {
            MigrationInfo item = plan[i];
            String expected = Integer.toString(i + 1);
            if (!expected.equals(String.valueOf(item.getVersion())) || item.getChecksum() == null
                    || item.getScript() == null || !item.getScript().endsWith(".sql")) {
                throw new IllegalStateException("Unexpected migration sequence");
            }
            if (!complete && item.getState() == MigrationState.PENDING) {
                pending = true;
            } else if (pending || item.getState() != MigrationState.SUCCESS) {
                throw new IllegalStateException("Migration history requires review");
            }
        }
    }

    // Query only catalog data and existing privileges through the application pool.
    // UserMapper reads the session view and checks, inserts and expires revocations.
    // Pin the V7 projection, join and both eligibility filters using PostgreSQL's catalog
    // rendering. A new server version must pass the fixture before rollout. Only fold spaces.
    private static final String SCHEMA = """
            WITH relations(rel,kind,cols) AS (VALUES
                ('t_product_sku','r','id tenant_id sku_code price stock version status'),
                ('t_order','r','order_no tenant_id idempotency_key total_amount pay_channel pay_trade_no query_token_hash payment_expires_at_ms close_failure_count close_retry_after_ms'),
                ('t_order_item','r','order_no sku_id quantity unit_price subtotal'),
                ('t_tenant','r','tenant_id status tenant_type'),
                ('t_user','r','id tenant_id role status security_revision must_change_password'),
                ('t_gov_scope','r','user_id tenant_id scope_type scope_value'),
                ('t_audit_log','r','actor_user_id action result'),
                ('t_merchant_profile','r','tenant_id shop_slug status'),
                ('v_active_session','v','user_id username tenant_id role security_revision must_change_password'),
                ('t_outbox_event','r','id tenant_id lease_until delivery_generation stream_id published_at next_attempt_at'),
                ('t_event_inbox','r','subscriber event_id tenant_id first_stream_id result processed_at'),
                ('t_event_quarantine','r','stream_name subscriber record_id reason attempts status'),
                ('t_event_redrive','r','event_id delivery_generation event_sha256 ticket reason'),
                ('t_revoked_session','r','fingerprint expires_at_epoch')
            ), keys(rel,idx,cols,pk,is_unique,predicate) AS (VALUES
                ('t_product_sku','uk_t_product_sku_tenant_code','tenant_id sku_code',false,true,NULL),
                ('t_order','uk_t_order_no','order_no',false,true,NULL),
                ('t_order','uk_t_order_idempotency','tenant_id idempotency_key',false,true,NULL),
                ('t_order','uk_order_channel_receipt','tenant_id pay_channel pay_trade_no',false,true,
                    'pay_channel IS NOT NULL AND pay_trade_no IS NOT NULL'),
                ('t_event_inbox','t_event_inbox_pkey','subscriber event_id',true,true,NULL),
                ('t_event_quarantine','t_event_quarantine_pkey','stream_name subscriber record_id',true,true,NULL),
                ('t_event_redrive','t_event_redrive_pkey','event_id delivery_generation',true,true,NULL),
                ('t_revoked_session','t_revoked_session_pkey','fingerprint',true,true,NULL),
                ('t_revoked_session','idx_revoked_session_expiry','expires_at_epoch',false,false,NULL),
                ('t_order','idx_order_close_due','payment_expires_at_ms id',false,false,
                    'status::text = ''STOCK_CONFIRMED''::text AND fulfillment_status::text = ''PENDING''::text '
                    || 'AND paid_at IS NULL AND pay_channel IS NULL AND pay_trade_no IS NULL '
                    || 'AND close_failure_count < 3 AND payment_expires_at_ms IS NOT NULL')
            )
            SELECT NOT EXISTS (
                SELECT 1 FROM relations r WHERE NOT EXISTS (
                    SELECT 1 FROM pg_catalog.pg_class c
                    WHERE c.oid=to_regclass(r.rel) AND c.relnamespace='public'::regnamespace
                      AND c.relkind::text=r.kind
                      AND string_to_array(r.cols,' ') <@ ARRAY(
                        SELECT a.attname::text FROM pg_catalog.pg_attribute a
                        WHERE a.attrelid=c.oid AND a.attnum>0 AND NOT a.attisdropped)
                )
            ) AND btrim(regexp_replace(
                    pg_catalog.pg_get_viewdef(to_regclass('public.v_active_session'),true),
                    '[[:space:]]+', ' ', 'g')) = (
                'SELECT u.id AS user_id, u.username, u.tenant_id, u.role, u.security_revision, u.must_change_password '
                || 'FROM t_user u JOIN t_tenant t ON t.tenant_id::text = u.tenant_id::text '
                || 'WHERE u.status::text = ''ACTIVE''::text AND t.status::text = ''ACTIVE''::text;'
            ) AND NOT EXISTS (
                SELECT 1 FROM keys k WHERE NOT EXISTS (
                    SELECT 1 FROM pg_catalog.pg_index i
                    WHERE i.indrelid=to_regclass(k.rel) AND i.indexrelid=to_regclass('public.' || k.idx)
                      AND i.indisvalid AND i.indisready AND i.indislive AND i.indisunique=k.is_unique
                      AND i.indisprimary=k.pk AND i.indimmediate
                      AND regexp_replace(pg_get_expr(i.indpred,i.indrelid,true),'[[:space:]]+', ' ', 'g')
                          IS NOT DISTINCT FROM k.predicate
                      AND ARRAY(SELECT pg_get_indexdef(i.indexrelid,n,true)
                                FROM generate_series(1,i.indnkeyatts) n ORDER BY n) = string_to_array(k.cols,' ')
                )
            ) AND NOT EXISTS (
                SELECT 1 FROM (VALUES
                    ('t_order','payment_expires_at_ms','bigint',false),
                    ('t_order','close_failure_count','integer',true),
                    ('t_order','close_retry_after_ms','bigint',true),
                    ('t_revoked_session','fingerprint','character varying(64)',true),
                    ('t_revoked_session','expires_at_epoch','bigint',true)
                ) spec(rel,col,datatype,required)
                WHERE NOT EXISTS (
                    SELECT 1 FROM pg_catalog.pg_attribute a
                    WHERE a.attrelid=to_regclass(spec.rel) AND a.attname=spec.col AND NOT a.attisdropped
                      AND a.attnotnull=spec.required AND format_type(a.atttypid,a.atttypmod)=spec.datatype
                )
            ) AND has_table_privilege(to_regclass('public.t_revoked_session'), 'DELETE')
              AND NOT EXISTS (
                SELECT 1 FROM (VALUES
                    ('t_revoked_session','fingerprint','SELECT'),
                    ('t_revoked_session','expires_at_epoch','SELECT'),
                    ('t_revoked_session','fingerprint','INSERT'),
                    ('t_revoked_session','expires_at_epoch','INSERT'),
                    ('v_active_session','user_id','SELECT'),
                    ('v_active_session','username','SELECT'),
                    ('v_active_session','tenant_id','SELECT'),
                    ('v_active_session','role','SELECT'),
                    ('v_active_session','security_revision','SELECT'),
                    ('v_active_session','must_change_password','SELECT')
                ) acl(rel,col,permission)
                WHERE has_column_privilege(to_regclass('public.' || acl.rel),acl.col,acl.permission)
                      IS NOT TRUE
            )
            """;

    void verifyRuntimeSchema() {
        try (var connection = runtime.getConnection(); var stmt = connection.createStatement()) {
            stmt.setQueryTimeout(10);
            try (var rows = stmt.executeQuery(SCHEMA)) {
                if (!rows.next() || !rows.getBoolean(1)) {
                    throw new IllegalStateException("Required database objects do not match this release");
                }
            }
        } catch (SQLException error) {
            // Driver messages can include connection details. Report only the SQL state.
            throw new IllegalStateException("Database contract check failed, SQL state " + error.getSQLState());
        }
    }
}

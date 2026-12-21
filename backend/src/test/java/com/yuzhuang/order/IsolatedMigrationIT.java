package com.yuzhuang.order;

import com.yuzhuang.config.VerifiedMigrationStrategy;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Opt-in rehearsal in a disposable cluster. The test accepts no application URL or user data. */
class IsolatedMigrationIT {
    @Test
    void onlyTheReviewedSequenceAndActualDatabaseObjectsCanStart(@TempDir Path root) throws Exception {
        try (var lab = new DeliveryLab(root)) {
            lab.start();
            var owner = lab.database();
            var admin = new JdbcTemplate(owner);
            int port = admin.queryForObject("SELECT inet_server_port()", Integer.class);
            admin.execute("CREATE DATABASE fixture_migration TEMPLATE template0");
            var data = new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:" + port
                    + "/fixture_migration?sslmode=disable&connectTimeout=4&socketTimeout=20",
                    owner.getUsername(), owner.getPassword());
            var sql = new JdbcTemplate(data);
            assertThat(sql.queryForObject("SHOW data_directory", String.class))
                    .isEqualTo(admin.queryForObject("SHOW data_directory", String.class));
            var strategy = new VerifiedMigrationStrategy(data);
            var flyway = Flyway.configure().dataSource(data).load();
            var wrongRuntime = new VerifiedMigrationStrategy(owner);
            assertThatThrownBy(() -> wrongRuntime.migrate(flyway)).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("targets differ");
            assertThat(sql.queryForObject("SELECT to_regclass('flyway_schema_history') IS NULL",
                    Boolean.class)).isTrue();
            for (var unsafe : new Flyway[]{
                    Flyway.configure().dataSource(data).outOfOrder(true).load(),
                    Flyway.configure().dataSource(data).table("unrelated_history").load(),
                    Flyway.configure().dataSource(data).schemas("other").load(),
                    Flyway.configure().dataSource(data).defaultSchema("other").load(),
                    Flyway.configure().dataSource(data).baselineOnMigrate(true).load(),
                    Flyway.configure().dataSource(data).validateOnMigrate(false).load(),
                    Flyway.configure().dataSource(data).cleanDisabled(false).load()}) {
                assertThatThrownBy(() -> strategy.migrate(unsafe)).isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("settings");
            }
            sql.execute("CREATE TABLE fixture_ai(id bigint PRIMARY KEY)");
            assertThatThrownBy(() -> strategy.migrate(flyway)).isInstanceOf(FlywayException.class);
            assertThat(sql.queryForObject("SELECT to_regclass('flyway_schema_history') IS NULL",
                    Boolean.class)).isTrue();
            sql.execute("DROP TABLE fixture_ai");
            Flyway.configure().dataSource(data).target("8").load().migrate();
            assertThat(flyway.info().applied()).hasSize(8);
            strategy.migrate(flyway);
            strategy.migrate(flyway);
            assertThat(flyway.info().applied()).hasSize(10);

            // Both catalogs now contain V1-V10 objects, so a column-only probe would be insufficient.
            assertThatThrownBy(() -> wrongRuntime.migrate(flyway)).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("targets differ");
            String sessionView = "CREATE OR REPLACE VIEW v_active_session AS SELECT u.id AS user_id, u.username,"
                    + " u.tenant_id, u.role, u.security_revision, u.must_change_password"
                    + " FROM t_user u JOIN t_tenant t ON t.tenant_id = u.tenant_id WHERE ";
            for (String change : new String[]{
                    "ALTER TABLE t_revoked_session RENAME TO missing_session",
                    "ALTER TABLE t_revoked_session ALTER COLUMN expires_at_epoch DROP NOT NULL",
                    "ALTER TABLE t_event_inbox RENAME COLUMN result TO other_result",
                    "ALTER TABLE t_order DROP CONSTRAINT uk_t_order_idempotency",
                    "DROP VIEW v_active_session",
                    // Keep the same column names and grants, change only session eligibility.
                    sessionView + "u.status='ACTIVE'",
                    sessionView + "t.status='ACTIVE'",
                    sessionView + "u.status='ACTIVE' OR t.status='ACTIVE'",
                    sessionView.replace("u.role,", "'STAFF'::varchar(32) AS role,")
                            + "u.status='ACTIVE' AND t.status='ACTIVE'",
                    "DROP INDEX idx_revoked_session_expiry",
                    "DROP INDEX idx_order_close_due; CREATE INDEX idx_order_close_due"
                            + " ON t_order(payment_expires_at_ms,id) WHERE payment_expires_at_ms IS NOT NULL",
                    "DROP INDEX uk_order_channel_receipt; CREATE UNIQUE INDEX uk_order_channel_receipt"
                            + " ON t_order(tenant_id,pay_channel,pay_trade_no) WHERE pay_channel IS NOT NULL"
            }) {
                // Use an isolated transaction for the schema drift and bind the runtime check to it.
                try (var connection = data.getConnection()) {
                    connection.setAutoCommit(false);
                    try (var statement = connection.createStatement()) {
                        statement.execute(change);
                        var runtime = new org.springframework.jdbc.datasource.SingleConnectionDataSource(connection, true);
                        var damaged = new VerifiedMigrationStrategy(runtime);
                        assertThatThrownBy(() -> damaged.migrate(flyway)).isInstanceOf(IllegalStateException.class)
                                .hasMessageContaining("objects");
                    } finally {
                        connection.rollback();
                    }
                }
                strategy.migrate(flyway);
            }

            sql.execute("CREATE ROLE fixture_sessions NOLOGIN");
            sql.execute("GRANT USAGE ON SCHEMA public TO fixture_sessions");
            sql.execute("GRANT SELECT ON v_active_session TO fixture_sessions");
            sql.execute("GRANT SELECT, INSERT, DELETE ON t_revoked_session TO fixture_sessions");
            for (String permission : new String[]{
                    "SELECT ON t_revoked_session", "INSERT ON t_revoked_session",
                    "DELETE ON t_revoked_session", "SELECT ON v_active_session",
                    "SELECT (username) ON v_active_session"
            }) {
                try (var connection = data.getConnection()) {
                    connection.setAutoCommit(false);
                    try (var statement = connection.createStatement()) {
                        var runtime = new org.springframework.jdbc.datasource.SingleConnectionDataSource(connection, true);
                        var restricted = new VerifiedMigrationStrategy(runtime);
                        statement.execute("SET LOCAL ROLE fixture_sessions");
                        restricted.migrate(flyway);
                        statement.execute("RESET ROLE");
                        if (permission.contains("username")) {
                            statement.execute("REVOKE SELECT ON v_active_session FROM fixture_sessions");
                            statement.execute("GRANT SELECT (user_id,tenant_id,role,security_revision,"
                                    + "must_change_password) ON v_active_session TO fixture_sessions");
                        } else {
                            statement.execute("REVOKE " + permission + " FROM fixture_sessions");
                        }
                        statement.execute("SET LOCAL ROLE fixture_sessions");
                        assertThatThrownBy(() -> restricted.migrate(flyway)).isInstanceOf(IllegalStateException.class)
                                .hasMessageContaining("objects");
                    } finally {
                        connection.rollback();
                    }
                }
            }

            var extra = Files.createDirectory(root.resolve("future"));
            Files.writeString(extra.resolve("V11__future.sql"), "CREATE TABLE fixture_future(id bigint);");
            var future = Flyway.configure().dataSource(data)
                    .locations("classpath:db/migration", "filesystem:" + extra).load();
            assertThatThrownBy(() -> strategy.migrate(future)).isInstanceOf(IllegalStateException.class);
            assertThat(flyway.info().applied()).hasSize(10);
            future.migrate();
            assertThatThrownBy(() -> strategy.migrate(flyway)).isInstanceOf(IllegalStateException.class);
            assertThat(future.info().applied()).hasSize(11);
            System.out.println("MIGRATION21 upgrade=8-10 restart=10 guards=7 mismatched=2 ai_only=1 drift=12 acl=5 future=2");
        }
    }
}

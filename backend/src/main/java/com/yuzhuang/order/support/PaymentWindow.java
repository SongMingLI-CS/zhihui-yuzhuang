package com.yuzhuang.order.support;

import com.yuzhuang.config.AppEnvironment;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Set;
import java.util.function.LongSupplier;

/** PostgreSQL wall time is sampled after lock acquisition, never at transaction start. */
@Component
public final class PaymentWindow {
    private final long lengthMs;
    private final boolean sandbox;
    private final LongSupplier clock;

    @Autowired
    public PaymentWindow(@Value("${yuzhuang.order.payment-timeout-minutes:30}") long minutes,
                         @Value("${yuzhuang.order.sandbox-enabled:false}") boolean enabled,
                         AppEnvironment environment, JdbcTemplate database) {
        this(minutes, enabled, environment, () -> database.execute((ConnectionCallback<Long>) connection -> {
            String vendor = connection.getMetaData().getDatabaseProductName();
            if ("H2".equals(vendor) && !environment.isProduction()) {
                return System.currentTimeMillis();
            }
            if (!"PostgreSQL".equals(vendor)) {
                throw new IllegalStateException("unsupported order clock");
            }
            try (var sql = connection.createStatement();
                 var rs = sql.executeQuery("SELECT floor(extract(epoch FROM clock_timestamp()) * 1000)::bigint")) {
                if (!rs.next()) {
                    throw new IllegalStateException("order clock unavailable");
                }
                return rs.getLong(1);
            }
        }));
    }

    public PaymentWindow(long minutes, boolean enabled, AppEnvironment environment, LongSupplier clock) {
        if (minutes <= 0) {
            throw new IllegalArgumentException("payment timeout must be positive");
        }
        this.lengthMs = Math.multiplyExact(minutes, 60_000L);
        this.sandbox = enabled && environment.isDemoEnabled()
                && Set.of("demo", "test").contains(environment.getName());
        this.clock = clock;
    }

    public boolean sandboxAllowed() {
        return sandbox;
    }

    public long nowMs() {
        return clock.getAsLong();
    }

    public long expiresAt(long startMs) {
        return Math.addExact(startMs, lengthMs);
    }

    public LocalDateTime localTime(long instantMs) {
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(instantMs), ZoneId.systemDefault());
    }
}

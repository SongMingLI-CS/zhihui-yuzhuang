package com.yuzhuang.order.support;

import com.yuzhuang.config.AppEnvironment;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Set;

/** One boundary for the checkout response, payment admission and timeout closure. */
@Component
public final class PaymentWindow {
    private final long minutes;
    private final boolean sandbox;

    public PaymentWindow(@Value("${yuzhuang.order.payment-timeout-minutes:30}") long minutes,
                         @Value("${yuzhuang.order.sandbox-enabled:false}") boolean enabled,
                         AppEnvironment environment) {
        if (minutes <= 0) {
            throw new IllegalArgumentException("payment timeout must be positive");
        }
        this.minutes = minutes;
        this.sandbox = enabled && environment.isDemoEnabled()
                && Set.of("demo", "test").contains(environment.getName());
    }

    public boolean sandboxAllowed() {
        return sandbox;
    }

    public LocalDateTime cutoff(LocalDateTime now) {
        return now.minusMinutes(minutes);
    }

    public long expiresAt(LocalDateTime createdAt) {
        return createdAt.plusMinutes(minutes).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }
}

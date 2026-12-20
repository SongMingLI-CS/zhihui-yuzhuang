package com.yuzhuang.order;

import com.yuzhuang.auth.context.AuthContext;
import com.yuzhuang.auth.context.AuthPrincipal;
import com.yuzhuang.auth.entity.User;
import com.yuzhuang.auth.enums.UserRole;
import com.yuzhuang.auth.mapper.UserMapper;
import com.yuzhuang.auth.security.SessionAccess;
import com.yuzhuang.common.exception.BusinessException;
import com.yuzhuang.tenant.entity.Tenant;
import com.yuzhuang.tenant.mapper.TenantMapper;
import com.yuzhuang.web.security.AuthGuardInterceptor;
import com.yuzhuang.web.security.EndpointSecurityPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.method.HandlerMethod;

import java.time.Instant;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class OfflineSessionTest {
    private final OfflineCommerceTest fixture = new OfflineCommerceTest();
    private SessionAccess access;
    private UserMapper users;
    private TenantMapper tenants;
    private Tenant shop;
    private AuthPrincipal current;
    private HandlerMethod handler;

    @BeforeEach
    void setUp() throws Exception {
        fixture.setup();
        var config = fixture.factory.getConfiguration();
        config.addMapper(UserMapper.class);
        config.addMapper(TenantMapper.class);
        users = fixture.db.getMapper(UserMapper.class);
        tenants = fixture.db.getMapper(TenantMapper.class);
        shop = Tenant.builder().tenantId("shop-a").status("ACTIVE").name("Fixture")
                .tenantType("VILLAGE").createdAt(LocalDateTime.now()).build();
        tenants.insert(shop);
        var user = User.builder().username("fixture").displayName("Fixture").passwordHash("unused")
                .role(UserRole.VILLAGE).status("ACTIVE").tenantId("shop-a").mustChangePassword(false)
                .createdAt(LocalDateTime.now()).build();
        users.insert(user);
        current = AuthPrincipal.builder().userId(user.getId()).username("fixture").tenantId("shop-a")
                .role("VILLAGE").securityRevision(0L).expiresAt(Instant.now().getEpochSecond() + 3600).build();
        AuthContext.set(current);
        access = new SessionAccess(users);
        handler = new HandlerMethod(this, getClass().getDeclaredMethod("setUp"));
    }

    @AfterEach
    void clear() throws Exception {
        AuthContext.clear();
        fixture.close();
    }

    private void rejected(String expected, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.getCode()).isEqualTo(expected));
    }

    private boolean allowed(String method, String path) {
        return new AuthGuardInterceptor(new EndpointSecurityPolicy(), access)
                .preHandle(new MockHttpServletRequest(method, "/api/v1/" + path),
                        new MockHttpServletResponse(), handler);
    }

    @Test
    void firstChangeBlocksBusinessButAllowsSelfServiceAndPublicGuestCalls() {
        assertThat(allowed("GET", "orders")).isTrue();
        users.updateById(User.builder().id(current.getUserId()).mustChangePassword(true).build());
        rejected("A1003", () -> allowed("GET", "events/recent"));
        rejected("A1003", () -> allowed("PUT", "products/42/profile"));
        assertThat(allowed("GET", "auth/me")).isTrue();
        assertThat(allowed("POST", "auth/password/change")).isTrue();
        assertThat(allowed("POST", "orders/guest/cancel")).isTrue();
        AuthContext.clear();
        assertThat(allowed("POST", "orders/guest/recover")).isTrue();
        rejected("A1002", () -> allowed("POST", "orders/ORD123/cancel"));
    }

    @Test
    void unmatchedProtectedOperationsAreDeniedAndIdentityMustMatch() {
        rejected("A1003", () -> allowed("PUT", "unregistered"));
        current.setRole("PLATFORM_ADMIN");
        rejected("A1002", () -> allowed("GET", "admin/users"));
        current.setRole("VILLAGE");
        current.setTenantId("shop-b");
        rejected("A1002", () -> access.requireCurrent(current, false));
        current.setTenantId("shop-a");
        current.setSecurityRevision(null);
        rejected("A1002", () -> access.requireCurrent(current, false));
        current.setSecurityRevision(0L);
        current.setExpiresAt(Instant.now().getEpochSecond());
        rejected("A1002", () -> access.requireCurrent(current, false));
    }

    @Test
    void revocationIsAtomicRejectsStaleWritersAndSurvivesReactivation() {
        Long id = current.getUserId();
        assertThat(users.reviseStatus(id, 0L, "DISABLED", LocalDateTime.now(), "test")).isOne();
        rejected("A1002", () -> access.requireCurrent(current, true));
        assertThat(users.reviseStatus(id, 0L, "ACTIVE", LocalDateTime.now(), null)).isZero();
        assertThat(users.reviseStatus(id, 1L, "ACTIVE", LocalDateTime.now(), null)).isOne();
        rejected("A1002", () -> access.requireCurrent(current, false));
        current.setSecurityRevision(2L);
        access.requireCurrent(current, false);
        assertThat(users.selectById(id).getDisabledAt()).isNull();
        assertThat(users.revisePassword(id, 1L, "unused", false, LocalDateTime.now())).isZero();
        assertThat(users.revisePassword(id, 2L, "unused", true, LocalDateTime.now())).isOne();
        rejected("A1002", () -> access.requireCurrent(current, false));
        current.setSecurityRevision(3L);
        rejected("A1003", () -> access.requireCurrent(current, false));
        assertThat(users.revisePassword(id, 3L, "unused", false, LocalDateTime.now())).isOne();
        current.setSecurityRevision(4L);
        assertThat(users.reviseScope(id, 4L)).isOne();
        rejected("A1002", () -> access.requireCurrent(current, true));
    }

    @Test
    void tenantStateAndDatabaseAvailabilityAreRequired() {
        shop.setStatus("DISABLED");
        tenants.updateById(shop);
        rejected("A1002", () -> access.requireCurrent(current, true));
        var offline = mock(UserMapper.class);
        when(offline.sessionState(current)).thenThrow(new IllegalStateException("fixture"));
        rejected("C5002", () -> new SessionAccess(offline).requireCurrent(current, false));
    }

    @Test
    void failedAttemptsAreAtomicAndAnExpiredLockStartsAFreshCounter() throws Exception {
        fixture.db.commit();
        var five = new java.util.concurrent.CountDownLatch(5);
        var start = new java.util.concurrent.CountDownLatch(1);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(5);
        var time = LocalDateTime.now().withNano(0);
        try {
            var work = java.util.stream.IntStream.range(0, 5).mapToObj(i -> pool.submit(() -> {
                try (var db = fixture.factory.openSession(false)) {
                    five.countDown();
                    if (!start.await(4, java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError("start");
                    int written = db.getMapper(UserMapper.class).failedLogin(current.getUserId(), 0L,
                            time, time.plusMinutes(15), 5);
                    db.commit();
                    return written;
                }
            })).toList();
            assertThat(five.await(4, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (var result : work) assertThat(result.get(10, java.util.concurrent.TimeUnit.SECONDS)).isOne();
        } finally {
            start.countDown();
            pool.shutdownNow();
        }
        Long id = current.getUserId();
        fixture.db.clearCache();
        assertThat(users.selectById(id).getFailedLoginCount()).isEqualTo(5);
        assertThat(users.selectById(id).getLockedUntil()).isEqualTo(time.plusMinutes(15));
        assertThat(users.successfulLogin(id, 0L, time.plusMinutes(2))).isZero();
        assertThat(users.failedLogin(id, 0L, time.plusMinutes(2), time.plusMinutes(17), 5)).isZero();
        assertThat(users.failedLogin(id, 0L, time.plusMinutes(15), time.plusMinutes(30), 5)).isOne();
        assertThat(users.selectById(id).getFailedLoginCount()).isOne();
        assertThat(users.selectById(id).getLockedUntil()).isNull();
        assertThat(users.successfulLogin(id, 0L, time.plusMinutes(16))).isOne();
        assertThat(users.selectById(id).getFailedLoginCount()).isZero();
        assertThat(users.reviseScope(id, 0L)).isOne();
        assertThat(users.failedLogin(id, 0L, time, time.plusMinutes(15), 5)).isZero();
        assertThat(users.successfulLogin(id, 0L, time)).isZero();
    }
}

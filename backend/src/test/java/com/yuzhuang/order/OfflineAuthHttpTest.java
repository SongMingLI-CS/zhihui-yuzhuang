package com.yuzhuang.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yuzhuang.admin.dto.AdminDtos;
import com.yuzhuang.admin.service.impl.PlatformAdminServiceImpl;
import com.yuzhuang.audit.service.AuditService;
import com.yuzhuang.auth.context.AuthContext;
import com.yuzhuang.auth.controller.AuthController;
import com.yuzhuang.auth.entity.User;
import com.yuzhuang.auth.enums.UserRole;
import com.yuzhuang.auth.filter.CsrfProtectionFilter;
import com.yuzhuang.auth.filter.JwtAuthenticationFilter;
import com.yuzhuang.auth.mapper.UserMapper;
import com.yuzhuang.auth.security.JwtService;
import com.yuzhuang.auth.security.PasswordEncoder;
import com.yuzhuang.auth.security.SessionAccess;
import com.yuzhuang.auth.security.SessionCookieService;
import com.yuzhuang.auth.service.impl.AuthServiceImpl;
import com.yuzhuang.common.exception.BusinessException;
import com.yuzhuang.config.AppEnvironment;
import com.yuzhuang.gov.mapper.GovScopeMapper;
import com.yuzhuang.order.controller.GuestOrderController;
import com.yuzhuang.order.controller.OrderController;
import com.yuzhuang.order.controller.OrderFulfillmentController;
import com.yuzhuang.order.controller.OrderPaymentController;
import com.yuzhuang.order.service.GuestOrderService;
import com.yuzhuang.tenant.entity.Tenant;
import com.yuzhuang.tenant.mapper.TenantMapper;
import com.yuzhuang.web.exception.GlobalExceptionHandler;
import com.yuzhuang.web.filter.TenantContextFilter;
import com.yuzhuang.web.security.AuthGuardInterceptor;
import com.yuzhuang.web.security.EndpointSecurityPolicy;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** Real controllers, filters, JWT and MyBatis. Standalone MockMvc; no server, real accounts or external DB. */
class OfflineAuthHttpTest {
    private final OfflineCommerceTest f = new OfflineCommerceTest();
    private final ObjectMapper json = new ObjectMapper();
    private final String initial = "X7" + UUID.randomUUID();
    private final String replacement = "A3" + UUID.randomUUID();
    private final String root = "/api/v1";
    private MockMvc api;
    private UserMapper users;
    private TenantMapper tenants;
    private GovScopeMapper scopes;
    private Long id;
    private Cookie session;
    private Cookie csrf;

    @BeforeEach
    void setup() {
        f.setup();
        var cfg = f.factory.getConfiguration();
        cfg.addMapper(UserMapper.class);
        cfg.addMapper(TenantMapper.class);
        cfg.addMapper(GovScopeMapper.class);
        users = f.db.getMapper(UserMapper.class);
        tenants = f.db.getMapper(TenantMapper.class);
        scopes = f.db.getMapper(GovScopeMapper.class);
        tenants.insert(Tenant.builder().tenantId("shop-a").status("ACTIVE").tenantType("VILLAGE")
                .name("Shop").region("R1").createdAt(LocalDateTime.now()).build());
        var user = User.builder().username("fixture").displayName("Fixture").passwordHash(PasswordEncoder.encode(initial))
                .role(UserRole.VILLAGE).status("ACTIVE").tenantId("shop-a").mustChangePassword(true)
                .createdAt(LocalDateTime.now()).build();
        users.insert(user);
        f.db.commit();
        id = user.getId();
        var jwt = new JwtService(UUID.randomUUID().toString(), 30, new AppEnvironment("test", false), json);
        var cookies = new SessionCookieService(true, "yz_session", false, "Lax", "", true, "X-CSRF-Token", "yz_csrf");
        var guard = new AuthGuardInterceptor(new EndpointSecurityPolicy(), new SessionAccess(users));
        var guest = new GuestOrderService(f.orders, f.payment);
        api = MockMvcBuilders.standaloneSetup(new AuthController(new AuthServiceImpl(users, jwt), cookies),
                        new OrderController(f.checkout), new GuestOrderController(guest),
                        new OrderPaymentController(f.payment), new OrderFulfillmentController(f.fulfillment, f.payment))
                .addFilters(new TenantContextFilter(), new JwtAuthenticationFilter(jwt, cookies),
                        new CsrfProtectionFilter(cookies))
                .addInterceptors(guard)
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @AfterEach
    void clear() throws Exception {
        AuthContext.clear();
        f.close();
    }

    private MockHttpServletResponse send(MockHttpServletRequestBuilder request, int status) throws Exception {
        var result = api.perform(request).andReturn();
        var response = result.getResponse();
        Throwable cause = result.getResolvedException();
        while (cause != null && cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
        String hint = cause == null ? "" : cause.getClass().getSimpleName();
        assertThat(response.getStatus()).as("%s %s", result.getRequest().getMethod(), hint).isEqualTo(status);
        assertThat(AuthContext.get()).isNull();
        return response;
    }

    private JsonNode success(MockHttpServletResponse response) throws Exception {
        JsonNode body = json.readTree(response.getContentAsByteArray());
        assertThat(body.path("code").asText()).isEqualTo("00000");
        return body.path("data");
    }

    private JsonNode login(String value) throws Exception {
        var result = send(post(root + "/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("username", "fixture", "password", value))), 200);
        session = result.getCookie("yz_session");
        csrf = result.getCookie("yz_csrf");
        assertThat(session != null && session.isHttpOnly()).isTrue();
        assertThat(csrf != null && !csrf.isHttpOnly()).isTrue();
        return success(result);
    }

    private MockHttpServletRequestBuilder write(String path, Object body) throws Exception {
        return post(root + path).cookie(session, csrf).header("X-CSRF-Token", csrf.getValue())
                .header("X-Tenant-Id", "shop-b").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(body));
    }

    private void rotate() throws Exception {
        var change = Map.of("currentPassword", initial, "newPassword", replacement);
        var response = send(write("/auth/password/change", change), 200);
        assertThat(success(response).path("changed").asBoolean()).isTrue();
        assertThat(response.getCookie("yz_session").getMaxAge()).isZero();
    }

    @Test
    void signInChangeAndSignInAgainEnforceCookieCsrfAndRevision() throws Exception {
        assertThat(login(initial).path("mustChangePassword").asBoolean()).isTrue();
        var me = send(get(root + "/auth/me").cookie(session), 200);
        assertThat(success(me).path("mustChangePassword").asBoolean()).isTrue();
        send(write("/orders/placeholder/start-picking", Map.of()), 403);
        send(post(root + "/auth/password/change").cookie(session, csrf), 403);
        send(write("/auth/password/change", Map.of("currentPassword", replacement, "newPassword", replacement)), 401);
        assertThat(users.selectById(id).getSecurityRevision()).isZero();
        rotate();
        send(get(root + "/auth/me").cookie(session), 401);
        send(get(root + "/auth/me").header("Authorization", "Bearer " + session.getValue()), 401);
        assertThat(login(replacement).path("user").path("mustChangePassword").asBoolean()).isFalse();
        assertThat(success(send(get(root + "/auth/me").cookie(session), 200)).path("tenantId").asText()).isEqualTo("shop-a");
        assertThat(users.reviseStatus(id, 1L, "DISABLED", LocalDateTime.now(), "fixture")).isOne();
        send(get(root + "/auth/me").cookie(session), 401);
        users.reviseStatus(id, 2L, "ACTIVE", LocalDateTime.now(), null);
        send(get(root + "/auth/me").cookie(session), 401);
        assertThat(login(replacement).path("mustChangePassword").asBoolean()).isFalse();
        assertThat(me.getHeader("Cache-Control")).contains("no-store");
    }

    @Test
    void logoutRevokesOnlyThePresentedSessionAndItsBearerCopy() throws Exception {
        login(initial);
        Cookie other = session;
        login(initial);
        Cookie current = session;
        Cookie proof = csrf;
        var result = send(write("/auth/logout", Map.of()), 200);
        assertThat(success(result).path("loggedOut").asBoolean()).isTrue();
        assertThat(result.getCookie("yz_session").getMaxAge()).isZero();
        send(get(root + "/auth/me").cookie(current), 401);
        assertThat(result.getCookie("yz_csrf").getMaxAge()).isZero();
        send(get(root + "/auth/me").header("Authorization", "Bearer " + current.getValue()), 401);
        send(get(root + "/auth/me").cookie(other), 200);
        assertThat(users.selectById(id).getSecurityRevision()).isZero();

        // A retry of a lost logout receipt cannot affect a later sign-in.
        login(initial);
        send(post(root + "/auth/logout").cookie(current, proof)
                .header("X-CSRF-Token", proof.getValue()), 200);
        send(get(root + "/auth/me").cookie(session), 200);
        send(post(root + "/auth/logout").header("Authorization", "Bearer " + other.getValue()), 200);
        send(get(root + "/auth/me").cookie(other), 401);
        send(get(root + "/auth/me").cookie(session), 200);
        send(post(root + "/auth/logout"), 200);
    }

    @Test
    void logoutRequiresCookieProofAndRejectsMixedSessions() throws Exception {
        login(initial);
        Cookie other = session;
        login(initial);
        send(post(root + "/auth/logout").cookie(session, csrf), 403);
        send(post(root + "/auth/logout").cookie(session, csrf).header("X-CSRF-Token", "wrong"), 403);
        var mixed = send(write("/auth/logout", Map.of())
                .header("Authorization", "Bearer " + other.getValue()), 401);
        assertThat(mixed.getCookie("yz_session") == null).isTrue();
        send(get(root + "/auth/me").cookie(other), 200);
        send(get(root + "/auth/me").cookie(session), 200);
    }

    @Test
    void storageFailureCannotConfirmLogoutOrClearTheBrowserSession() throws Exception {
        login(initial);
        try (var stmt = f.db.getConnection().createStatement()) {
            stmt.execute("ALTER TABLE t_revoked_session RENAME TO fixture_unavailable");
        }
        var failure = send(write("/auth/logout", Map.of()), 503);
        assertThat(json.readTree(failure.getContentAsByteArray()).path("code").asText()).isEqualTo("C5002");
        assertThat(failure.getCookie("yz_session") == null && failure.getCookie("yz_csrf") == null).isTrue();
        try (var stmt = f.db.getConnection().createStatement()) {
            stmt.execute("ALTER TABLE fixture_unavailable RENAME TO t_revoked_session");
            stmt.execute("INSERT INTO t_revoked_session VALUES ('expired', 1), ('live', 9999999999)");
        }
        send(get(root + "/auth/me").cookie(session), 200);
        send(write("/auth/logout", Map.of()), 200);
        send(get(root + "/auth/me").cookie(session), 401);
        try (var stmt = f.db.getConnection().createStatement();
             var rows = stmt.executeQuery("SELECT fingerprint FROM t_revoked_session ORDER BY expires_at_epoch")) {
            assertThat(rows.next() && rows.getString(1).matches("[0-9a-f]{64}")).isTrue();
            assertThat(rows.next() && "live".equals(rows.getString(1))).isTrue();
            assertThat(rows.next()).isFalse();
        }
    }

    @Test
    void duplicateBrowserIdentityOrMissingProofIsRejected() throws Exception {
        login(initial);
        var shadow = new Cookie("yz_session", session.getValue());
        send(get(root + "/auth/me").cookie(session, shadow), 401);
        send(get(root + "/auth/me").cookie(session).header("Authorization", "Bearer different"), 401);
        send(post(root + "/auth/password/change").cookie(session, new Cookie("yz_csrf", ""))
                .header("X-CSRF-Token", ""), 403);
        send(write("/auth/password/change", Map.of()).header("X-CSRF-Token", csrf.getValue()), 403);
        assertThat(users.selectById(id).getSecurityRevision()).isZero();
    }

    @Test
    void guestReplayAndRecoveryThenAuthorizedFulfillment() throws Exception {
        String intent = "h5r-" + UUID.randomUUID().toString().replace("-", "");
        String proof = UUID.randomUUID().toString().replace("-", "");
        var body = OfflineCommerceTest.request(f.id);
        body.setRecoveryToken(proof);
        body.getReceiverAddress().setPhone("13" + "0".repeat(9));
        var request = post(root + "/orders/checkout").header("X-Tenant-Id", "shop-a")
                .header("X-Idempotency-Key", intent).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(body));
        JsonNode first = success(send(request, 200));
        assertThat(first.path("replayed").asBoolean()).isFalse();
        var again = success(send(request, 200));
        assertThat(again.path("replayed").asBoolean()).isTrue();
        String number = first.path("orderNo").asText();
        assertThat(number).isNotBlank().isEqualTo(again.path("orderNo").asText());
        var lookup = Map.of("orderNo", number, "queryToken", proof);
        for (String shop : new String[]{"shop-a", "shop-b"}) {
            boolean own = shop.equals("shop-a");
            send(post(root + "/orders/guest/lookup").header("X-Tenant-Id", shop)
                    .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(lookup)),
                    own ? 200 : 404);
            var items = success(send(post(root + "/orders/guest/list").header("X-Tenant-Id", shop)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsBytes(Map.of("items", java.util.List.of(lookup)))), 200));
            assertThat(items.get(0).path("valid").asBoolean()).isEqualTo(own);
        }
        send(post(root + "/orders/guest/cancel").header("X-Tenant-Id", "shop-b")
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(lookup)), 404);
        var recovery = Map.of("idempotencyKey", intent, "recoveryToken", proof);
        for (String shop : new String[]{"shop-a", "shop-b"}) {
            var recovered = send(post(root + "/orders/guest/recover").header("X-Tenant-Id", shop)
                    .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(recovery)),
                    shop.equals("shop-a") ? 200 : 404);
            if (shop.equals("shop-a")) {
                var found = success(recovered);
                assertThat(found.path("orderNo").asText()).isEqualTo(number);
                assertThat(found.toString().contains(proof)).isFalse();
                assertThat(found.toString().contains(body.getReceiverAddress().getPhone())).isFalse();
            }
        }
        String path = "/orders/" + number;
        send(post(root + path + "/start-picking"), 401);
        login(initial);
        rotate();
        login(replacement);
        send(write(path + "/start-picking", Map.of()), 409);
        success(send(write(path + "/pay/sandbox", OfflineCommerceTest.PAY), 200));
        for (String step : new String[]{"start-picking", "mark-ready", "ship"}) {
            success(send(write(path + "/" + step, Map.of("carrier","demo","trackingNo","sample")), 200));
        }
        assertThat(f.orders.selectCount(null)).isOne();
        assertThat(f.orders.selectList(null).get(0).getFulfillmentStatus().name()).isEqualTo("SHIPPED");
        assertThat(f.products.selectById(f.id).getStock()).isEqualTo(3);
        assertThat(f.events.selectCount(null)).isEqualTo(2);
    }

    @Test
    void adminWritesRequireReceiptAndAnExistingScope() {
        var audit = mock(AuditService.class);
        var service = new PlatformAdminServiceImpl(tenants, users, scopes, audit);
        var create = new AdminDtos.UserCreateRequest("shop-a", "govfixture", initial,
                "Test", "GOVERNMENT", null);
        var gov = service.createUser(create);
        verify(audit).recordRequired(eq("USER_CREATE"), eq("USER"), eq(gov.id().toString()), anyString(), eq(true));
        for (var grant : new AdminDtos.GovScopeGrantRequest[]{
                new AdminDtos.GovScopeGrantRequest("TENANT", "unknown"),
                new AdminDtos.GovScopeGrantRequest("REGION", "R"),
                new AdminDtos.GovScopeGrantRequest("ALL", "unspecified")}) {
            assertThatThrownBy(() -> service.grantScope(gov.id(), grant)).isInstanceOf(BusinessException.class);
        }
        assertThat(scopes.selectCount(null)).isZero();
        service.grantScope(gov.id(), new AdminDtos.GovScopeGrantRequest("REGION", "R1"));
        assertThat(users.selectById(gov.id()).getSecurityRevision()).isOne();
        assertThat(scopes.selectCount(null)).isOne();
        f.db.commit();
        doThrow(new IllegalStateException("audit offline")).when(audit).recordRequired(
                eq("TENANT_CREATE"), anyString(), anyString(), anyString(), eq(true));
        assertThatThrownBy(() -> service.createTenant(new AdminDtos.TenantUpsertRequest(
                "shop-b", "synthetic", null, "VILLAGE", null))).isInstanceOf(IllegalStateException.class);
        f.db.rollback();
        assertThat(tenants.selectCount(null)).isOne();
    }

    @Test
    void requestIdIsUniqueBoundedAndIndependentOfBusinessData() throws Exception {
        var filter = new com.yuzhuang.web.filter.TraceIdFilter();
        for (String[] values : new String[][] {
                {"demo_trace-42"}, {}, {"not valid"}, {"a".repeat(65)}, {"first", "second"}
        }) {
            var req = new org.springframework.mock.web.MockHttpServletRequest();
            var res = new MockHttpServletResponse();
            for (var value : values) req.addHeader("X-Request-Id", value);
            filter.doFilter(req, res, (incoming, outgoing) -> {
                String id = com.yuzhuang.common.trace.TraceContext.getRequestId();
                if (values.length == 1 && "demo_trace-42".equals(values[0])) {
                    assertThat(id).isEqualTo(values[0]);
                } else {
                    assertThat(id).matches("req-[a-fA-F0-9-]{32,36}");
                }
                assertThat(res.getHeader("X-Request-Id")).isEqualTo(id);
            });
            assertThat(com.yuzhuang.common.trace.TraceContext.getRequestId())
                    .isNotEqualTo(res.getHeader("X-Request-Id"));
        }
    }
}

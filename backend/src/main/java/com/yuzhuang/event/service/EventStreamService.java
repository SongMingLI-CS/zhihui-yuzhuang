package com.yuzhuang.event.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yuzhuang.auth.context.AuthPrincipal;
import com.yuzhuang.auth.enums.UserRole;
import com.yuzhuang.event.dto.EventItem;
import com.yuzhuang.common.enums.ResultCode;
import com.yuzhuang.common.exception.BusinessException;
import com.yuzhuang.gov.service.GovScopeService;
import com.yuzhuang.outbox.entity.OutboxEvent;
import com.yuzhuang.outbox.mapper.OutboxEventMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 真实业务事件流服务（阶段 D）。
 *
 * <p>数据来源：{@code t_outbox_event}（订单事件与订单同事务落库，真实可靠）。
 * 租户范围由**已验证主体**推导：
 * <ul>
 *   <li>PLATFORM_ADMIN → 全域（{@code null}）；</li>
 *   <li>GOVERNMENT → 其 {@code t_gov_scope} 授权租户集合（ALL 授权限启用的业务租户）；</li>
 *   <li>VILLAGE / COOPERATIVE → 仅本租户。</li>
 * </ul>
 * 无可见租户时直接返回空列表（不查库），避免越权与无效查询。
 */
@Slf4j
@Service
public class EventStreamService {

    private static final int MAX_LIMIT = 200;
    private static final int DEFAULT_LIMIT = 30;
    private static final Set<String> ORDER_TYPES = Set.of("ORDER_CREATED", "ORDER_PAID", "ORDER_CANCELLED");

    private final OutboxEventMapper outboxEventMapper;
    private final GovScopeService govScopeService;
    private final ObjectMapper objectMapper;

    public EventStreamService(OutboxEventMapper outboxEventMapper,
                              GovScopeService govScopeService,
                              ObjectMapper objectMapper) {
        this.outboxEventMapper = outboxEventMapper;
        this.govScopeService = govScopeService;
        this.objectMapper = objectMapper;
    }

    /**
     * 解析可见租户范围。
     *
     * @return {@code null} 表示全域；否则为可见租户集合（可能为空 = 无可见范围）
     */
    public Set<String> resolveScope(AuthPrincipal principal) {
        if (principal == null) {
            return Set.of();
        }
        String role = principal.getRole();
        if (UserRole.PLATFORM_ADMIN.name().equals(role)) {
            return null;
        }
        if (UserRole.GOVERNMENT.name().equals(role)) {
            GovScopeService.ScopeResolution scope = govScopeService.resolve(principal);
            return new LinkedHashSet<>(scope.tenantIds());
        }
        if (!UserRole.VILLAGE.name().equals(role) && !UserRole.COOPERATIVE.name().equals(role)) {
            return Set.of();
        }
        String tenant = principal.getTenantId();
        return tenant == null || tenant.isBlank() ? Set.of() : Set.of(tenant);
    }

    /** 拉取事件（afterId 为游标，null 表示最新一批）。 */
    public List<EventItem> recent(AuthPrincipal principal, Long afterId, Integer limit) {
        Set<String> scope = resolveScope(principal);
        List<EventItem> rows = recentByScope(scope, afterId, limit);
        if (!rows.isEmpty() && !Objects.equals(scope, resolveScope(principal))) {
            throw new BusinessException(ResultCode.FORBIDDEN, "授权范围已变化，请重新获取事件");
        }
        return rows;
    }

    /**
     * A browser cursor is a hint, never an acknowledgement. Resume only if the referenced
     * row is still visible and no more than one batch follows it. The dashboard regularly
     * refreshes the complete visible window to repair late commits and status changes.
     */
    public boolean requiresReset(Set<String> scope, long cursor, int batch) {
        if (scope != null && scope.isEmpty()) return true;
        int count = Math.min(MAX_LIMIT, Math.max(1, batch)) + 1;
        return outboxEventMapper.selectEventsAfter(scope, null, count).stream()
                .noneMatch(row -> Objects.equals(row.getId(), cursor));
    }

    /**
     * 按已解析的范围拉取事件（SSE 按轮询周期重新核对授权，
     * 避免在线程池线程中读取 ThreadLocal）。
     *
     * @param scope {@code null} = 全域；空集合 = 无可见范围
     */
    public List<EventItem> recentByScope(Set<String> scope, Long afterId, Integer limit) {
        if (afterId != null && afterId < 0) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "事件游标不能为负数");
        }
        if (scope != null && scope.isEmpty()) {
            return List.of();
        }
        int size = limit == null || limit <= 0 ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT);
        List<OutboxEvent> events = outboxEventMapper.selectEventsAfter(scope, afterId, size);
        if (afterId == null) {
            events = new ArrayList<>(events);
            Collections.reverse(events);
        }
        return events.stream().map(this::toItem).toList();
    }

    private EventItem toItem(OutboxEvent event) {
        boolean order = "ORDER".equals(event.getAggregateType()) && event.getEventType() != null
                && ORDER_TYPES.contains(event.getEventType());
        String type = order ? event.getEventType() : "OTHER";
        String ref = order && event.getAggregateId() != null && event.getAggregateId().matches("ORD[A-Za-z0-9_-]{1,61}")
                ? event.getAggregateId() : "";
        String label = switch (type) {
            case "ORDER_CREATED" -> "新订单创建";
            case "ORDER_PAID" -> "订单已登记支付";
            case "ORDER_CANCELLED" -> "订单已取消/关闭";
            default -> "业务事件";
        };
        return EventItem.builder()
                .id(event.getId())
                .tenantId(event.getTenantId())
                .eventType(type)
                .aggregateId(ref)
                .summary(label + (ref.isEmpty() ? "" : " · " + ref) + (order ? amount(event) : ""))
                .status(event.getStatus())
                .createdAt(event.getCreatedAt() == null ? null : event.getCreatedAt().toString())
                .build();
    }

    /** Only a bounded nonnegative decimal from the order payload belongs on the dashboard. */
    private String amount(OutboxEvent event) {
        String payload = event.getPayload();
        if (payload == null || payload.isBlank() || payload.length() > 8192) {
            return "";
        }
        try {
            JsonNode node = objectMapper.readTree(payload);
            JsonNode amount = node == null ? null : node.get("totalAmount");
            if (amount != null && amount.isNumber() && amount.asText().matches("[0-9]{1,12}(\\.[0-9]{1,2})?")) {
                return " · ¥" + amount.decimalValue().setScale(2).toPlainString();
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException | ArithmeticException ignored) {
            log.debug("[events] amount unavailable id={}", event.getId());
        }
        return "";
    }
}

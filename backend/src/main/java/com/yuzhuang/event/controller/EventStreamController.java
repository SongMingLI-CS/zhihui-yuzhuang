package com.yuzhuang.event.controller;

import com.yuzhuang.auth.context.AuthContext;
import com.yuzhuang.auth.context.AuthPrincipal;
import com.yuzhuang.auth.security.SessionAccess;
import com.yuzhuang.common.api.ApiResponse;
import com.yuzhuang.common.enums.ResultCode;
import com.yuzhuang.common.exception.BusinessException;
import com.yuzhuang.event.dto.EventItem;
import com.yuzhuang.event.service.EventStreamService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * 真实业务事件流接口（阶段 D）。
 *
 * <ul>
 *   <li>{@code GET /api/v1/events/recent}：按 id 游标拉取真实事件（轮询/首屏，JSON）；</li>
 *   <li>{@code GET /api/v1/events/stream}：SSE 长连接，数据源同为 Outbox 真实事件。</li>
 * </ul>
 * 二者均需有效会话（B 端同源 Cookie 或 Bearer），范围由 {@link EventStreamService}
 * 依据已验证主体与政府授权范围推导；<b>不存在</b>客户端模拟事件。
 */
@Slf4j
@Tag(name = "事件流", description = "真实业务事件（Outbox）轮询与 SSE 推送")
@RestController
@RequestMapping("/api/v1/events")
public class EventStreamController {

    /** SSE 单连接最长存活时间（毫秒）：到期正常结束，浏览器 EventSource 会自动重连。 */
    private static final long STREAM_TIMEOUT_MS = 5L * 60L * 1000L;
    /** 轮询间隔（秒）。 */
    private static final long POLL_SECONDS = 3L;
    /** 单次拉取上限。 */
    private static final int BATCH = 50;

    private final SessionAccess sessions;
    private final EventStreamService eventStreamService;
    private final ScheduledExecutorService eventStreamScheduler;

    // Per-instance aggregates only. No endpoint, caller details, request headers or unbounded labels.
    private long opened;
    private long active;
    private final Map<String, Long> closedCounts = new TreeMap<>();

    public record StreamStats(long opened, long active, Map<String, Long> closed) { }

    public synchronized StreamStats streamStats() {
        return new StreamStats(opened, active, Map.copyOf(closedCounts));
    }

    private synchronized void opened() {
        opened++;
        active++;
        log.info("[events] stream opened active={} opened={}", active, opened);
    }

    private synchronized void closed(String reason) {
        active--;
        long count = closedCounts.merge(reason, 1L, Long::sum);
        log.info("[events] stream closed reason={} count={} active={}", reason, count, active);
    }

    public EventStreamController(EventStreamService eventStreamService,
                                 ScheduledExecutorService eventStreamScheduler,
                                 SessionAccess sessions) {
        this.sessions = sessions;
        this.eventStreamService = eventStreamService;
        this.eventStreamScheduler = eventStreamScheduler;
    }

    @Operation(summary = "按游标拉取真实业务事件（JSON 轮询）")
    @GetMapping("/recent")
    public ApiResponse<List<EventItem>> recent(
            @RequestParam(value = "afterId", required = false) Long afterId,
            @RequestParam(value = "limit", required = false) Integer limit) {
        return ApiResponse.success(eventStreamService.recent(AuthContext.require(), afterId, limit));
    }

    @Operation(summary = "真实业务事件 SSE 流（5 分钟自动断开后由浏览器重连）")
    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(
            @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId) {
        AuthPrincipal principal = AuthContext.require();
        AtomicReference<Long> cursor = new AtomicReference<>(parseCursor(lastEventId));
        Set<String> scope = eventStreamService.resolveScope(principal);
        SseEmitter emitter = new SseEmitter(STREAM_TIMEOUT_MS);
        AtomicReference<ScheduledFuture<?>> scheduled = new AtomicReference<>();
        AtomicBoolean closed = new AtomicBoolean();
        AtomicBoolean resume = new AtomicBoolean(cursor.get() != null);
        opened();
        Consumer<String> stop = reason -> {
            if (closed.compareAndSet(false, true)) {
                ScheduledFuture<?> task = scheduled.get();
                if (task != null) task.cancel(false);
                closed(reason);
            }
        };
        emitter.onCompletion(() -> stop.accept("complete"));
        emitter.onError(error -> stop.accept("transport"));
        emitter.onTimeout(() -> {
            stop.accept("timeout");
            emitter.complete();
        });

        // The scheduler has no request ThreadLocal. Re-evaluate grants using the original principal.
        Runnable tick = () -> {
            if (closed.get()) return;
            try {
                sessions.requireCurrent(principal, false);
                if (!Objects.equals(scope, eventStreamService.resolveScope(principal))) {
                    reset(emitter, stop, "scope");
                    return;
                }
                if (resume.getAndSet(false) && eventStreamService.requiresReset(scope, cursor.get(), BATCH)) {
                    reset(emitter, stop, "window");
                    return;
                }
                List<EventItem> items = eventStreamService.recentByScope(scope, cursor.get(), BATCH);
                // A logout, account change or grant revision may have committed while
                // the database was reading this batch. Never publish that stale snapshot.
                if (!items.isEmpty()) {
                    sessions.requireCurrent(principal, false);
                    if (!Objects.equals(scope, eventStreamService.resolveScope(principal))) {
                        reset(emitter, stop, "scope");
                        return;
                    }
                }
                for (EventItem item : items) {
                    if (closed.get()) return;
                    emitter.send(SseEmitter.event().id(item.getId().toString()).name("event").data(item));
                    cursor.set(item.getId());
                }
                if (items.isEmpty()) {
                    emitter.send(SseEmitter.event().comment("hb"));
                }
            } catch (IOException transport) {
                // Servlet containers signal the failed write through the async error callback.
                stop.accept("transport");
            } catch (BusinessException denied) {
                stop.accept(ResultCode.UNAUTHORIZED.getCode().equals(denied.getCode())
                        || ResultCode.FORBIDDEN.getCode().equals(denied.getCode()) ? "session" : "dependency");
                emitter.complete();
            } catch (RuntimeException failure) {
                stop.accept("exception");
                log.debug("[events] stream closed type={}", failure.getClass().getSimpleName());
                emitter.complete();
            }
        };
        try {
            ScheduledFuture<?> task = eventStreamScheduler.scheduleWithFixedDelay(tick, 0L, POLL_SECONDS, TimeUnit.SECONDS);
            scheduled.set(task);
            if (closed.get() && !task.isCancelled()) task.cancel(false);
        } catch (RuntimeException failure) {
            stop.accept("scheduler");
            throw new BusinessException(ResultCode.DEPENDENT_SERVICE_ERROR, "事件流暂不可用");
        }
        return emitter;
    }

    private static void reset(SseEmitter emitter, Consumer<String> stop, String reason) throws IOException {
        emitter.send(SseEmitter.event().name("reset").id("").data(reason));
        stop.accept(reason);
        emitter.complete();
    }

    /** A client disconnect can also arrive on the servlet's final asynchronous dispatch. */
    @ExceptionHandler(IOException.class)
    public void disconnected(IOException error, HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        if (response.isCommitted() && "/api/v1/events/stream".equals(request.getRequestURI())
                && response.getContentType() != null && response.getContentType().startsWith(MediaType.TEXT_EVENT_STREAM_VALUE)) {
            // The response is already an SSE stream. Writing another JSON response is invalid.
            return;
        }
        throw error;
    }

    private static Long parseCursor(String value) {
        if (value == null || value.isEmpty()) return null;
        try {
            if (value.matches("[0-9]{1,19}")) return Long.parseLong(value);
        } catch (NumberFormatException overflow) {
            // Same client error as malformed cursors.
        }
        throw new BusinessException(ResultCode.PARAM_ERROR, "无效的事件游标");
    }
}

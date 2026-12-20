package com.yuzhuang.web.filter;

import com.yuzhuang.common.constant.HeaderNames;
import com.yuzhuang.common.trace.TraceContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import java.util.Collections;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * 链路追踪过滤器：
 * <ul>
 *   <li>从 {@code X-Request-Id} 读取链路 ID，缺失则生成 {@code req-<uuid>}；</li>
 *   <li>写入 SLF4J MDC（供日志/响应体 requestId 复用）；</li>
 *   <li>回写 {@code X-Request-Id} 响应头。</li>
 * </ul>
 */
@Slf4j
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class TraceIdFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        var headers = Collections.list(request.getHeaders(HeaderNames.X_REQUEST_ID));
        String requestId = headers.size() == 1 && headers.get(0).matches("[A-Za-z0-9._-]{1,64}")
                ? headers.get(0) : TraceContext.generateRequestId();
        try {
            TraceContext.setRequestId(requestId);
            response.setHeader(HeaderNames.X_REQUEST_ID, requestId);
            filterChain.doFilter(request, response);
            if (!request.isAsyncStarted()) {
                log.info("[request] requestId={} status={}", requestId, response.getStatus());
            } else {
                log.info("[request] requestId={} async_started", requestId);
            }
        } catch (IOException | ServletException | RuntimeException ex) {
            // The response may already have started; never claim success or include raw details.
            log.warn("[request] requestId={} interrupted", requestId);
            throw ex;
        } finally {
            TraceContext.clear();
        }
    }
}

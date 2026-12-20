package com.yuzhuang.web.filter;

import com.yuzhuang.common.constant.HeaderNames;
import com.yuzhuang.common.context.TenantContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * 租户上下文过滤器：从 {@code X-Tenant-Id} 提取租户标识写入
 * {@link TenantContext}（线程级）。请求头未经身份校验，不写入日志上下文。
 * 缺省回退 {@code global}。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 2)
public class TenantContextFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        try {
            TenantContext.setTenantId(request.getHeader(HeaderNames.X_TENANT_ID));
            filterChain.doFilter(request, response);
        } finally {
            TenantContext.clear();
        }
    }
}

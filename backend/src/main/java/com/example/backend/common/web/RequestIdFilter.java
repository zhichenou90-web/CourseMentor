package com.example.backend.common.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;

/**
 * 统一生成或规范化 X-Request-Id，并透传到请求属性、响应头与日志 MDC。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestIdFilter extends OncePerRequestFilter {

    public static final String HEADER_NAME = "X-Request-Id";
    public static final String ATTR_NAME = "courseMentorRequestId";
    private static final String MDC_KEY = "requestId";

    /** 设置请求标识的请求属性、响应头和日志上下文，并在请求结束时清理日志上下文。 */
    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String incoming = request.getHeader(HEADER_NAME);
        String requestId = normalizeRequestId(incoming);
        request.setAttribute(ATTR_NAME, requestId);
        response.setHeader(HEADER_NAME, requestId);
        MDC.put(MDC_KEY, requestId);
        try {
            filterChain.doFilter(request, response);
        } finally {
            MDC.remove(MDC_KEY);
        }
    }

    /** 接收符合长度及字符约束的标识，其他情况生成新标识。 */
    private String normalizeRequestId(String incoming) {
        if (StringUtils.hasText(incoming)) {
            String trimmed = incoming.trim();
            if (trimmed.length() <= 64 && trimmed.matches("[A-Za-z0-9._-]+")) {
                return trimmed;
            }
        }
        return "req-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    /** 读取当前请求的追踪标识，供业务响应和日志关联使用。 */
    public static String currentRequestId(HttpServletRequest request) {
        Object attr = request.getAttribute(ATTR_NAME);
        return attr instanceof String value ? value : "req-unknown";
    }
}

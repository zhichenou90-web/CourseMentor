package com.example.backend.config;

import com.example.backend.common.api.InternalAuthException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * 拦截所有 /internal/v1/** 请求，强制校验来自 FastAPI 的独立 Bearer 服务凭证。
 */
@Component
public class InternalAuthConfig implements WebMvcConfigurer {

    private final AppProperties properties;

    /** 接收包含入站凭据的应用配置。 */
    public InternalAuthConfig(AppProperties properties) {
        this.properties = properties;
    }

    /** 为内部服务路径注册鉴权拦截器。 */
    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new HandlerInterceptor() {
            /** 校验 Bearer 凭据，分别处理未提交和不匹配的情况。 */
            @Override
            public boolean preHandle(
                    HttpServletRequest request,
                    HttpServletResponse response,
                    Object handler
            ) {
                String authHeader = request.getHeader(HttpHeaders.AUTHORIZATION);
                if (!StringUtils.hasText(authHeader) || !authHeader.startsWith("Bearer ")) {
                    throw new InternalAuthException(
                            HttpStatus.UNAUTHORIZED,
                            "INTERNAL_AUTH_REQUIRED",
                            "内部接口未认证",
                            "缺少有效的内部服务 Bearer 凭证。"
                    );
                }
                String token = authHeader.substring("Bearer ".length()).trim();
                String expected = properties.getInternalAuth().getInboundToken();
                if (!StringUtils.hasText(token) || !constantTimeEquals(token, expected)) {
                    throw new InternalAuthException(
                            HttpStatus.FORBIDDEN,
                            "INTERNAL_AUTH_FORBIDDEN",
                            "内部接口鉴权失败",
                            "内部服务凭证无效，拒绝访问。"
                    );
                }
                return true;
            }
        }).addPathPatterns("/internal/v1/**");
    }

    /** 比较收到的凭据和配置值，避免逐字符提前返回。 */
    private boolean constantTimeEquals(String actual, String expected) {
        if (actual == null || expected == null) {
            return false;
        }
        return MessageDigest.isEqual(
                actual.getBytes(StandardCharsets.UTF_8),
                expected.getBytes(StandardCharsets.UTF_8)
        );
    }
}

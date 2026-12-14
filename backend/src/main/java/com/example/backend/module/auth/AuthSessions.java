package com.example.backend.module.auth;

import com.example.backend.common.api.ApiResponse;
import com.example.backend.common.web.RequestIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.stereotype.Component;

/**
 * 统一签发、轮换和刷新浏览器认证会话与 CSRF 令牌的辅助组件。
 */
@Component
class AuthSessions {

    private final HttpSessionSecurityContextRepository contexts;
    private final HttpSessionCsrfTokenRepository tokens;

    /** 注入安全上下文仓储与 CSRF 令牌仓储。 */
    AuthSessions(HttpSessionSecurityContextRepository contexts, HttpSessionCsrfTokenRepository tokens) {
        this.contexts = contexts;
        this.tokens = tokens;
    }

    /** 为已认证或刚注册的账号轮换会话 ID 与 CSRF 令牌、写入安全上下文并返回无缓存资料响应。 */
    ResponseEntity<ApiResponse<UserView>> establish(
            Authentication auth,
            UserView profile,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        request.changeSessionId();
        tokens.saveToken(null, request, response);
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(auth);
        SecurityContextHolder.setContext(context);
        contexts.saveContext(context, request, response);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(ApiResponse.of(profile, RequestIdFilter.currentRequestId(request)));
    }

    /** 根据数据库最新的 {@link AccountMapper.LoginRow} 构造并建立登录会话。 */
    ResponseEntity<ApiResponse<UserView>> establishForRow(
            AccountMapper.LoginRow row,
            UserView profile,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        var principal = new BrowserSecurity.SessionUser(row);
        var auth = UsernamePasswordAuthenticationToken.authenticated(principal, null, principal.getAuthorities());
        return establish(auth, profile, request, response);
    }

    /** 改密递增值递增 {@code session_version} 后，仅刷新当前浏览器会话中的认证主体而保持登录态。 */
    void refreshCurrentPrincipal(
            AccountMapper.LoginRow latestRow,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        var principal = new BrowserSecurity.SessionUser(latestRow);
        var auth = UsernamePasswordAuthenticationToken.authenticated(principal, null, principal.getAuthorities());
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(auth);
        SecurityContextHolder.setContext(context);
        contexts.saveContext(context, request, response);
    }
}

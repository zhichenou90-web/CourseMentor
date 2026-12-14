package com.example.backend.module.auth;

import com.example.backend.common.api.ApiResponse;
import com.example.backend.common.api.GlobalExceptionHandler;
import com.example.backend.common.web.RequestIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AccountStatusException;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.authentication.logout.SecurityContextLogoutHandler;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/** 提供浏览器登录、当前用户、退出及 CSRF 接口。 */
@RestController
@RequestMapping("/api/v1/auth")
class AuthController {
    private final AuthenticationManager authentication;
    private final AccountMapper accounts;
    private final AuthSessions sessions;
    private final LoginRateLimiter rateLimiter;

    /** 组装认证、账号查询、会话签发及登录限流依赖。 */
    AuthController(
            AuthenticationManager authentication,
            AccountMapper accounts,
            AuthSessions sessions,
            LoginRateLimiter rateLimiter
    ) {
        this.authentication = authentication;
        this.accounts = accounts;
        this.sessions = sessions;
        this.rateLimiter = rateLimiter;
    }

    /** 接收平台账号名或邮箱及密码。 */
    record LoginRequest(@NotBlank @Size(max = 254) String loginName, @NotBlank @Size(max = 256) String password) {
    }

    /** 为当前浏览器会话签发或读取 CSRF 令牌，响应禁止缓存。 */
    @GetMapping("/csrf")
    ResponseEntity<?> csrf(CsrfToken csrf, HttpServletRequest request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(
                ApiResponse.of(Map.of("csrfToken", csrf.getToken()), RequestIdFilter.currentRequestId(request)));
    }

    /** 校验账号及来源限流后验证密码和账号状态，轮换会话标识与 CSRF 令牌并保存认证上下文。 */
    @PostMapping("/login")
    ResponseEntity<?> login(@Valid @RequestBody LoginRequest body, HttpServletRequest request,
                            HttpServletResponse response) {
        String trace = RequestIdFilter.currentRequestId(request);
        String loginName = body.loginName().strip();
        String remoteAddr = request.getRemoteAddr();
        var blocked = rateLimiter.checkBlockedRetryAfterSeconds(loginName, remoteAddr);
        if (blocked.isPresent()) {
            long retryAfter = blocked.getAsLong();
            var problem = GlobalExceptionHandler.buildProblem(HttpStatus.TOO_MANY_REQUESTS, "login-rate-limited",
                    "登录尝试过于频繁", "登录失败次数过多，请在 " + retryAfter + " 秒后再试。", "RATE_LIMITED", trace);
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .header(HttpHeaders.RETRY_AFTER, Long.toString(retryAfter))
                    .contentType(org.springframework.http.MediaType.APPLICATION_PROBLEM_JSON)
                    .body(problem.getBody());
        }

        Authentication auth;
        try {
            auth = authentication.authenticate(
                    UsernamePasswordAuthenticationToken.unauthenticated(loginName, body.password()));
        } catch (BadCredentialsException | AccountStatusException ex) {
            rateLimiter.recordFailure(loginName, remoteAddr);
            return loginFailed(trace);
        }
        var user = (BrowserSecurity.SessionUser) auth.getPrincipal();
        var profile = accounts.activeProfile(Long.parseLong(user.getUsername()), user.sessionVersion);
        if (profile == null) {
            rateLimiter.recordFailure(loginName, remoteAddr);
            return loginFailed(trace);
        }
        rateLimiter.recordSuccess(loginName);
        return sessions.establish(auth, profile, request, response);
    }

    /** 返回统一的登录失败响应。 */
    private ResponseEntity<?> loginFailed(String trace) {
        return GlobalExceptionHandler.buildProblem(HttpStatus.UNAUTHORIZED, "login-failed",
                "登录失败", "账号或密码错误，或账号已停用。", "LOGIN_FAILED", trace);
    }

    /** 返回安全过滤器已核验的当前用户资料。 */
    @GetMapping("/me")
    ApiResponse<UserView> me(@RequestAttribute(BrowserSecurity.PROFILE) UserView profile, HttpServletRequest request) {
        return ApiResponse.of(profile, RequestIdFilter.currentRequestId(request));
    }

    /** 注销当前安全上下文并使浏览器会话失效。 */
    @PostMapping("/logout")
    ResponseEntity<Void> logout(HttpServletRequest request, HttpServletResponse response, Authentication auth) {
        new SecurityContextLogoutHandler().logout(request, response, auth);
        return ResponseEntity.noContent().header(HttpHeaders.CACHE_CONTROL, "no-store").build();
    }
}

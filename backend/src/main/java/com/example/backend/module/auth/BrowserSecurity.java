package com.example.backend.module.auth;

import com.example.backend.common.api.GlobalExceptionHandler;
import com.example.backend.common.web.RequestIdFilter;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.crypto.password.Pbkdf2PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.logout.SecurityContextLogoutHandler;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRequestHandler;
import org.springframework.security.web.csrf.XorCsrfTokenRequestAttributeHandler;
import java.util.function.Supplier;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.Locale;

/** 定义浏览器业务接口的会话认证、CSRF 校验和角色访问规则。 */
@Configuration
class BrowserSecurity {
    static final String PROFILE = "courseMentor.activeAccount";

    /** 创建和现有密码摘要兼容的 PBKDF2 编码器。 */
    @Bean
    PasswordEncoder passwordEncoder() {
        return Pbkdf2PasswordEncoder.defaultsForSpringSecurity_v5_8();
    }

    /** 按账号名或已验证邮箱加载凭据，并交给 Spring Security 校验密码。 */
    @Bean
    AuthenticationManager authenticationManager(AccountMapper accounts, PasswordEncoder encoder) {
        var provider = new DaoAuthenticationProvider(loginName -> {
            var emailAccount = loginName.contains("@") ? accounts.loginByEmail(EmailAccountService.normalize(loginName)) : null;
            var row = emailAccount != null || loginName.length() > 64 ? emailAccount : accounts.loginRow(loginName);
            if (row == null || !("ADMIN".equals(row.role()) || "STUDENT".equals(row.role()))) {
                throw new UsernameNotFoundException("账号不可用");
            }
            return new SessionUser(row);
        });
        provider.setPasswordEncoder(encoder);
        return new ProviderManager(provider);
    }

    /** 在安全主体中记录登录时的账号会话版本。 */
    static final class SessionUser extends User {
        final long sessionVersion;

        /** 从账号记录构造登录安全主体及其角色权限。 */
        SessionUser(AccountMapper.LoginRow row) {
            super(Long.toString(row.id()), row.passwordHash(), "ACTIVE".equals(row.accountStatus()),
                    true, true, true, AuthorityUtils.createAuthorityList("ROLE_" + row.role()));
            this.sessionVersion = row.sessionVersion();
        }
    }

    /** 配置基于会话保存的 CSRF 令牌和请求头名称。 */
    @Bean
    HttpSessionCsrfTokenRepository csrfRepository() {
        var repository = new HttpSessionCsrfTokenRepository();
        repository.setHeaderName("X-CSRF-Token");
        return repository;
    }

    /** 创建用于保存和恢复浏览器认证状态的会话仓库。 */
    @Bean
    HttpSessionSecurityContextRepository browserContexts() {
        return new HttpSessionSecurityContextRepository();
    }

    /** 配置公开 API 的访问角色、CSRF、错误响应和账号复核过滤器。 */
    @Bean
    SecurityFilterChain browserChain(HttpSecurity http, HttpSessionCsrfTokenRepository csrf,
                                    HttpSessionSecurityContextRepository contexts, ObjectMapper json,
                                    AccountMapper accounts) throws Exception {
        http.securityMatcher("/api/v1/**")
                .securityContext(config -> config.securityContextRepository(contexts))
                .csrf(config -> config.csrfTokenRepository(csrf).csrfTokenRequestHandler(new HeaderCsrfHandler()))
                .requestCache(config -> config.disable())
                .logout(config -> config.disable())
                .authorizeHttpRequests(auth -> auth
                        .dispatcherTypeMatchers(DispatcherType.ASYNC).permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/health", "/api/v1/auth/csrf").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/auth/login", "/api/v1/auth/login/email-code",
                                "/api/v1/auth/email/code", "/api/v1/auth/register",
                                "/api/v1/auth/password/reset").permitAll()
                        .requestMatchers("/api/v1/auth/me", "/api/v1/auth/logout", "/api/v1/account/**").authenticated()
                        .requestMatchers("/api/v1/admin/**").hasRole("ADMIN")
                        .anyRequest().hasRole("STUDENT"))
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((req, res, ex) -> problem(json, req, res,
                                HttpStatus.UNAUTHORIZED, "AUTH_REQUIRED", "请先登录"))
                        .accessDeniedHandler((req, res, ex) -> {
                            boolean csrfFailure = ex instanceof CsrfException;
                            problem(json, req, res, HttpStatus.FORBIDDEN,
                                    csrfFailure ? "CSRF_REJECTED" : "ROLE_FORBIDDEN",
                                    csrfFailure ? "页面凭据已失效，请重新提交" : "当前账号无权访问此功能");
                        }))
                .addFilterAfter(new ActiveAccountFilter(accounts), SecurityContextHolderFilter.class);
        return http.build();
    }

    /** 通过指定请求头读取经过掩码处理的 CSRF 令牌。 */
    private static final class HeaderCsrfHandler implements CsrfTokenRequestHandler {
        private final XorCsrfTokenRequestAttributeHandler delegate = new XorCsrfTokenRequestAttributeHandler();

        /** 为当前请求提供经过掩码处理的 CSRF 令牌。 */
        @Override
        public void handle(HttpServletRequest request, HttpServletResponse response, Supplier<CsrfToken> token) {
            delegate.handle(request, response, token);
        }

        /** 从约定的请求头获取并解析提交的 CSRF 令牌。 */
        @Override
        public String resolveCsrfTokenValue(HttpServletRequest request, CsrfToken token) {
            return request.getHeader(token.getHeaderName()) == null
                    ? null : delegate.resolveCsrfTokenValue(request, token);
        }
    }

    /** 将过滤器中的认证或权限错误写为标准问题详情。 */
    private static void problem(ObjectMapper json, HttpServletRequest req, HttpServletResponse res,
                                HttpStatus status, String code, String message) throws IOException {
        var body = GlobalExceptionHandler.buildProblem(status, code.toLowerCase(Locale.ROOT).replace('_', '-'),
                message, message, code, RequestIdFilter.currentRequestId(req)).getBody();
        res.setStatus(status.value());
        res.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        json.writeValue(res.getOutputStream(), body);
    }

    // 已有会话再次访问时复核账号状态。停用或改变角色后须重新登录。
    /** 在浏览器请求中复核账号状态、角色及会话版本。 */
    private static final class ActiveAccountFilter extends OncePerRequestFilter {
        private final AccountMapper accounts;

        /** 接收账号查询依赖，用于复核已登录会话。 */
        ActiveAccountFilter(AccountMapper accounts) {
            this.accounts = accounts;
        }

        /** 清除已失效账号的会话，并向后续控制器提供已复核的用户资料。 */
        @Override
        protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
                throws IOException, ServletException {
            var auth = SecurityContextHolder.getContext().getAuthentication();
            if (auth != null && auth.isAuthenticated()) {
                var profile = auth.getPrincipal() instanceof SessionUser user
                        ? accounts.activeProfile(Long.parseLong(user.getUsername()), user.sessionVersion) : null;
                if (profile == null || auth.getAuthorities().stream()
                        .noneMatch(role -> role.getAuthority().equals("ROLE_" + profile.role()))) {
                    new SecurityContextLogoutHandler().logout(req, res, auth);
                } else {
                    req.setAttribute(PROFILE, profile);
                }
            }
            chain.doFilter(req, res);
        }
    }
}

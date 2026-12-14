package com.example.backend.module.auth;

import com.example.backend.common.api.ApiResponse;
import com.example.backend.common.api.GlobalExceptionHandler;
import com.example.backend.common.web.RequestIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.CacheControl;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Locale;

/** 提供邮箱验证码下发、学生注册（自动建立会话）、邮箱快捷登录及密码重置接口。 */
@RestController
@RequestMapping("/api/v1/auth")
class EmailAccountController {
    private static final String ASCII = "[\\x21-\\x7e]+";
    private final EmailAccountService service;
    private final AuthSessions sessions;

    /** 接收账号验证码业务服务与会话签发器。 */
    EmailAccountController(EmailAccountService service, AuthSessions sessions) {
        this.service = service;
        this.sessions = sessions;
    }

    /** 接收申请邮件验证码所需的邮箱和用途（仅限公开未登录场景：REGISTER / RESET_PASSWORD / LOGIN）。 */
    record SendCode(@NotBlank @Email @Pattern(regexp = ASCII) @Size(max = 254) String email,
                    @NotNull EmailAccountService.Purpose purpose) {
    }

    /** 接收创建学生账号所需的邮箱、验证码、显示名和符合强度规则的密码。 */
    record Register(@NotBlank @Email @Pattern(regexp = ASCII) @Size(max = 254) String email,
                    @NotBlank @Size(max = 32) String displayName,
                    @NotBlank @Size(min = 8, max = 128) String password,
                    @NotBlank @Pattern(regexp = "[0-9]{6}") String code) {
    }

    /** 接收邮箱验证码快捷登录所需的邮箱和 6 位数字验证码。 */
    record EmailCodeLogin(@NotBlank @Email @Pattern(regexp = ASCII) @Size(max = 254) String email,
                          @NotBlank @Pattern(regexp = "[0-9]{6}") String code) {
    }

    /** 接收通过邮箱重置密码所需的验证码和新密码。 */
    record Reset(@NotBlank @Email @Pattern(regexp = ASCII) @Size(max = 254) String email,
                 @NotBlank @Size(min = 8, max = 128) String password,
                 @NotBlank @Pattern(regexp = "[0-9]{6}") String code) {
    }

    /** 为当前浏览器会话申请公开账号场景（注册/重置密码/快捷登录）的 6 位邮件验证码。 */
    @PostMapping("/email/code")
    ResponseEntity<Void> sendCode(@Valid @RequestBody SendCode body, HttpServletRequest request) {
        if (body.purpose() == EmailAccountService.Purpose.BIND_EMAIL) {
            throw new EmailAccountService.AccountError(
                    org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY,
                    "UNSUPPORTED_PURPOSE",
                    "请登录后前往个人中心申请绑定邮箱验证码。");
        }
        service.send(EmailAccountService.normalize(body.email()), body.purpose(),
                request.getSession().getId(), request.getRemoteAddr());
        return completed();
    }

    /** 校验注册验证码、创建学生账号并直接建立登录会话。 */
    @PostMapping("/register")
    ResponseEntity<ApiResponse<UserView>> register(
            @Valid @RequestBody Register body,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        var authAccount = service.registerAndLoad(
                EmailAccountService.normalize(body.email()),
                request.getSession().getId(),
                body.code(),
                body.displayName(),
                body.password());
        return sessions.establishForRow(authAccount.loginRow(), authAccount.profile(), request, response);
    }

    /** 校验邮箱快捷登录验证码并建立已认证会话。 */
    @PostMapping("/login/email-code")
    ResponseEntity<ApiResponse<UserView>> loginByEmailCode(
            @Valid @RequestBody EmailCodeLogin body,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        var authAccount = service.verifyEmailLogin(
                EmailAccountService.normalize(body.email()),
                request.getSession().getId(),
                body.code());
        return sessions.establishForRow(authAccount.loginRow(), authAccount.profile(), request, response);
    }

    /** 校验重置验证码并设置新密码。 */
    @PostMapping("/password/reset")
    ResponseEntity<Void> reset(@Valid @RequestBody Reset body, HttpServletRequest request) {
        service.resetPassword(EmailAccountService.normalize(body.email()), request.getSession().getId(),
                body.code(), body.password());
        return completed();
    }

    /** 生成禁止缓存的空响应，表示操作已完成。 */
    private static ResponseEntity<Void> completed() {
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    /** 将账号流程异常转换成带请求标识的标准错误响应。 */
    @ExceptionHandler(EmailAccountService.AccountError.class)
    ResponseEntity<ProblemDetail> accountError(EmailAccountService.AccountError error, HttpServletRequest request) {
        return GlobalExceptionHandler.buildProblem(error.status,
                error.code.toLowerCase(Locale.ROOT).replace('_', '-'), "账号操作未完成",
                error.getMessage(), error.code, RequestIdFilter.currentRequestId(request));
    }
}

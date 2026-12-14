package com.example.backend.module.auth;

import com.example.backend.common.api.ApiResponse;
import com.example.backend.common.api.GlobalExceptionHandler;
import com.example.backend.common.web.MediaStreams;
import com.example.backend.common.web.RequestIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.Locale;

/**
 * 为已登录学生及管理员提供本人资料、自定义头像、学习偏好、密码修改与邮箱绑定接口。
 */
@RestController
@RequestMapping("/api/v1/account")
class AccountProfileController {

    private static final String ASCII = "[\\x21-\\x7e]+";
    private final AccountProfileService profiles;
    private final EmailAccountService emails;

    /** 注入个人资料服务与邮箱验证码服务。 */
    AccountProfileController(AccountProfileService profiles, EmailAccountService emails) {
        this.profiles = profiles;
        this.emails = emails;
    }

    /** 接收本人基本资料与学习个性化偏好修改请求。 */
    record UpdateProfileRequest(
            @Size(max = 32) String displayName,
            @Size(max = 200) String bio,
            @Size(max = 64) String avatarPreset,
            @Size(max = 32) String learningGoal,
            @Min(15) @Max(240) Integer dailyTargetMinutes,
            @Size(max = 32) String aiAnswerStyle
    ) {
    }

    /** 接收已登录账号修改密码所需的原密码与新密码。 */
    record ChangePasswordRequest(
            @NotBlank @Size(max = 256) String currentPassword,
            @NotBlank @Size(min = 8, max = 128) String newPassword
    ) {
    }

    /** 接收申请绑定/换绑邮箱验证码的邮箱地址。 */
    record BindEmailCodeRequest(
            @NotBlank @Email @Pattern(regexp = ASCII) @Size(max = 254) String email
    ) {
    }

    /** 接收确认绑定/换绑邮箱所需的地址与 6 位数字验证码。 */
    record BindEmailConfirmRequest(
            @NotBlank @Email @Pattern(regexp = ASCII) @Size(max = 254) String email,
            @NotBlank @Pattern(regexp = "[0-9]{6}") String code
    ) {
    }

    /** 查询当前登录账号最新个人资料与学习偏好。 */
    @GetMapping("/profile")
    ResponseEntity<ApiResponse<UserView>> profile(
            @RequestAttribute(BrowserSecurity.PROFILE) UserView current,
            HttpServletRequest request
    ) {
        UserView view = profiles.currentProfile(Long.parseLong(current.userId()));
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(ApiResponse.of(view, RequestIdFilter.currentRequestId(request)));
    }

    /** 修改本人昵称、个人简介、预设头像与个性化学习偏好。 */
    @PatchMapping("/profile")
    ResponseEntity<ApiResponse<UserView>> updateProfile(
            @RequestAttribute(BrowserSecurity.PROFILE) UserView current,
            @Valid @RequestBody UpdateProfileRequest body,
            HttpServletRequest request
    ) {
        UserView updated = profiles.updateProfile(
                Long.parseLong(current.userId()),
                body.displayName(),
                body.bio(),
                body.avatarPreset(),
                body.learningGoal(),
                body.dailyTargetMinutes(),
                body.aiAnswerStyle());
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(ApiResponse.of(updated, RequestIdFilter.currentRequestId(request)));
    }

    /** 上传并启用自定义头像图片（PNG/JPEG/WEBP，≤ 2 MB）。 */
    @PostMapping("/avatar")
    ResponseEntity<ApiResponse<UserView>> uploadAvatar(
            @RequestAttribute(BrowserSecurity.PROFILE) UserView current,
            @RequestParam("file") MultipartFile file,
            HttpServletRequest request
    ) {
        UserView updated = profiles.uploadAvatar(Long.parseLong(current.userId()), file);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(ApiResponse.of(updated, RequestIdFilter.currentRequestId(request)));
    }

    /** 清除当前头像并恢复默认首字显示。 */
    @DeleteMapping("/avatar")
    ResponseEntity<ApiResponse<UserView>> removeAvatar(
            @RequestAttribute(BrowserSecurity.PROFILE) UserView current,
            HttpServletRequest request
    ) {
        UserView updated = profiles.removeAvatar(Long.parseLong(current.userId()));
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(ApiResponse.of(updated, RequestIdFilter.currentRequestId(request)));
    }

    /** 安全流式输出本人当前上传的自定义头像文件。 */
    @GetMapping("/avatar")
    void avatar(
            @RequestAttribute(BrowserSecurity.PROFILE) UserView current,
            @RequestHeader HttpHeaders headers,
            HttpServletResponse response
    ) throws IOException {
        AvatarFiles.LoadedAvatar loaded = profiles.loadOwnAvatar(Long.parseLong(current.userId()));
        if (loaded == null) {
            response.sendError(HttpStatus.NOT_FOUND.value());
            return;
        }
        MediaStreams.write(loaded.resource(), loaded.mediaType(), loaded.filename(), headers, response);
    }

    /** 核对当前密码并修改登录密码，自动刷新当前浏览器会话主体。 */
    @PostMapping("/password")
    ResponseEntity<Void> changePassword(
            @RequestAttribute(BrowserSecurity.PROFILE) UserView current,
            @Valid @RequestBody ChangePasswordRequest body,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        profiles.changePassword(
                Long.parseLong(current.userId()),
                body.currentPassword(),
                body.newPassword(),
                request,
                response);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    /** 为当前登录账号发送绑定或换绑邮箱所需的 6 位验证码。 */
    @PostMapping("/email/code")
    ResponseEntity<Void> sendBindCode(
            @RequestAttribute(BrowserSecurity.PROFILE) UserView current,
            @Valid @RequestBody BindEmailCodeRequest body,
            HttpServletRequest request
    ) {
        String normalized = EmailAccountService.normalize(body.email());
        if (normalized.equalsIgnoreCase(current.email()) && current.emailVerified()) {
            throw new EmailAccountService.AccountError(
                    HttpStatus.CONFLICT, "EMAIL_ALREADY_BOUND", "该邮箱已绑定到当前账号，无需重复绑定。");
        }
        emails.send(normalized, EmailAccountService.Purpose.BIND_EMAIL,
                request.getSession().getId(), request.getRemoteAddr());
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    /** 校验绑定邮箱验证码并更新当前账号的已验证邮箱。 */
    @PostMapping("/email/bind")
    ResponseEntity<ApiResponse<UserView>> confirmBindEmail(
            @RequestAttribute(BrowserSecurity.PROFILE) UserView current,
            @Valid @RequestBody BindEmailConfirmRequest body,
            HttpServletRequest request
    ) {
        UserView updated = emails.verifyBindEmail(
                Long.parseLong(current.userId()),
                EmailAccountService.normalize(body.email()),
                request.getSession().getId(),
                body.code());
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(ApiResponse.of(updated, RequestIdFilter.currentRequestId(request)));
    }

    /** 将个人中心业务异常统一转为标准问题详情响应。 */
    @ExceptionHandler(EmailAccountService.AccountError.class)
    ResponseEntity<ProblemDetail> handleAccountError(EmailAccountService.AccountError error, HttpServletRequest request) {
        return GlobalExceptionHandler.buildProblem(
                error.status,
                error.code.toLowerCase(Locale.ROOT).replace('_', '-'),
                "个人账号操作未完成",
                error.getMessage(),
                error.code,
                RequestIdFilter.currentRequestId(request));
    }
}

package com.example.backend.module.auth;

import com.example.backend.common.api.ApiResponse;
import com.example.backend.common.api.GlobalExceptionHandler;
import com.example.backend.common.web.MediaStreams;
import com.example.backend.common.web.RequestIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Locale;

/**
 * 为管理员后台提供轻量级平台账号检索、用户头像查看与学生账号启停控制接口。
 */
@RestController
@RequestMapping("/api/v1/admin/users")
class AdminUserController {

    private final AdminUserService users;

    /** 注入管理端用户服务。 */
    AdminUserController(AdminUserService users) {
        this.users = users;
    }

    /** 接收账号状态变更请求。 */
    record UpdateStatusRequest(@NotBlank @Size(max = 16) String accountStatus) {
    }

    /** 分页查询平台账号列表与邮箱绑定/学习偏好概况。 */
    @GetMapping
    ResponseEntity<ApiResponse<AdminUserService.AdminUserPage>> list(
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String role,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size,
            HttpServletRequest request
    ) {
        var result = users.list(keyword, role, status, page, size);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(ApiResponse.of(result, RequestIdFilter.currentRequestId(request)));
    }

    /** 启用或停用指定学生账号（管理员账号受保护不可更改）。 */
    @PatchMapping("/{userId}/status")
    ResponseEntity<ApiResponse<AdminUserService.AdminUserItem>> updateStatus(
            @RequestAttribute(BrowserSecurity.PROFILE) UserView admin,
            @PathVariable long userId,
            @Valid @RequestBody UpdateStatusRequest body,
            HttpServletRequest request
    ) {
        var updated = users.updateStatus(Long.parseLong(admin.userId()), userId, body.accountStatus());
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(ApiResponse.of(updated, RequestIdFilter.currentRequestId(request)));
    }

    /** 为管理员安全流式读取指定用户已上传的自定义头像。 */
    @GetMapping("/{userId}/avatar")
    void avatar(
            @PathVariable long userId,
            @RequestHeader HttpHeaders headers,
            HttpServletResponse response
    ) throws IOException {
        var loaded = users.loadUserAvatar(userId);
        if (loaded == null) {
            response.sendError(HttpStatus.NOT_FOUND.value());
            return;
        }
        MediaStreams.write(loaded.resource(), loaded.mediaType(), loaded.filename(), headers, response);
    }

    /** 将管理端用户操作异常统一转为标准问题详情响应。 */
    @ExceptionHandler(EmailAccountService.AccountError.class)
    ResponseEntity<ProblemDetail> handleAccountError(EmailAccountService.AccountError error, HttpServletRequest request) {
        return GlobalExceptionHandler.buildProblem(
                error.status,
                error.code.toLowerCase(Locale.ROOT).replace('_', '-'),
                "用户管理操作未完成",
                error.getMessage(),
                error.code,
                RequestIdFilter.currentRequestId(request));
    }
}

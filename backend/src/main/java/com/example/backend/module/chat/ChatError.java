package com.example.backend.module.chat;

import com.example.backend.common.api.GlobalExceptionHandler;
import com.example.backend.common.web.RequestIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Locale;

/** 承载课程会话管理、同步问答轮次、引用预览与批量删除产生的受控业务异常。 */
public class ChatError extends RuntimeException {
    final HttpStatus status;
    final String code;
    final String title;

    /** 创建携带 HTTP 状态码、稳定错误码、标题与用户提示的异常。 */
    public ChatError(HttpStatus status, String code, String title, String message) {
        super(message);
        this.status = status;
        this.code = code;
        this.title = title;
    }

    /** 使用默认标题创建会话业务异常。 */
    public ChatError(HttpStatus status, String code, String message) {
        this(status, code, "会话操作未完成", message);
    }

    /** 返回统一的资源不存在异常，避免暴露他人会话或草稿课程。 */
    public static ChatError notFound() {
        return new ChatError(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "资源不存在", "请求的课程、会话或引用资源不存在。");
    }

    /** 返回缺少幂等键异常。 */
    public static ChatError missingIdempotencyKey() {
        return new ChatError(HttpStatus.BAD_REQUEST, "MISSING_IDEMPOTENCY_KEY", "缺少幂等键", "请提供有效的 Idempotency-Key 请求头。");
    }

    /** 返回幂等键与请求内容冲突异常。 */
    public static ChatError idempotencyConflict() {
        return new ChatError(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT", "幂等键冲突", "同一 Idempotency-Key 已用于其他请求内容。");
    }

    /** 将会话模块异常映射为 RFC 9457 标准问题详情，优先级高于全局兜底处理器。 */
    @Order(Ordered.HIGHEST_PRECEDENCE)
    @RestControllerAdvice(basePackageClasses = ChatError.class)
    static class Handler {
        /** 构造带 requestId 的标准错误响应，隐藏内部实现细节。 */
        @ExceptionHandler(ChatError.class)
        ResponseEntity<ProblemDetail> handle(ChatError ex, HttpServletRequest request) {
            return GlobalExceptionHandler.buildProblem(
                    ex.status,
                    ex.code.toLowerCase(Locale.ROOT).replace('_', '-'),
                    ex.title,
                    ex.getMessage(),
                    ex.code,
                    RequestIdFilter.currentRequestId(request)
            );
        }
    }
}

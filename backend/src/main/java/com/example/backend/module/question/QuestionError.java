package com.example.backend.module.question;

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

/** 承载题库管理、在线练习、错题本与学习统计模块产生的受控业务异常。 */
public class QuestionError extends RuntimeException {
    final HttpStatus status;
    final String code;
    final String title;

    /** 创建携带 HTTP 状态码、业务错误码、标题与用户提示的异常。 */
    public QuestionError(HttpStatus status, String code, String title, String message) {
        super(message);
        this.status = status;
        this.code = code;
        this.title = title;
    }

    /** 使用默认标题创建业务异常。 */
    public QuestionError(HttpStatus status, String code, String message) {
        this(status, code, "题库或练习操作未完成", message);
    }

    /** 返回统一的资源不存在异常，避免暴露跨课程、草稿或非本人记录。 */
    public static QuestionError notFound() {
        return new QuestionError(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "资源不存在", "请求的课程、题目或图片资源不存在。");
    }

    /** 返回并发修订号冲突异常。 */
    public static QuestionError revisionConflict() {
        return new QuestionError(HttpStatus.CONFLICT, "VERSION_CONFLICT", "版本已变更", "内容已被其他操作更新，请刷新后重试。");
    }

    /** 返回缺少幂等键异常。 */
    public static QuestionError missingIdempotencyKey() {
        return new QuestionError(HttpStatus.BAD_REQUEST, "MISSING_IDEMPOTENCY_KEY", "缺少幂等键", "请提供有效的 Idempotency-Key 请求头。");
    }

    /** 返回同键不同内容的幂等冲突异常。 */
    public static QuestionError idempotencyConflict() {
        return new QuestionError(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT", "幂等键冲突", "同一 Idempotency-Key 已用于其他请求内容，请更换新键重试。");
    }

    /** 将题库与练习模块异常转换为 RFC 9457 标准问题详情，优先级高于全局兜底处理器。 */
    @Order(Ordered.HIGHEST_PRECEDENCE)
    @RestControllerAdvice(basePackageClasses = QuestionError.class)
    static class Handler {
        /** 构造带 requestId 的标准错误响应，不暴露堆栈或内部路径。 */
        @ExceptionHandler(QuestionError.class)
        ResponseEntity<ProblemDetail> handle(QuestionError ex, HttpServletRequest request) {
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

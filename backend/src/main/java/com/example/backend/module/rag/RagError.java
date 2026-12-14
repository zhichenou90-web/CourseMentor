package com.example.backend.module.rag;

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

/** 承载 RAG 检索与执行凭据校验产生的受控业务异常。 */
public class RagError extends RuntimeException {
    final HttpStatus status;
    final String code;

    /** 创建携带 HTTP 状态码、稳定错误码与用户提示的异常。 */
    public RagError(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    /** 返回统一的资源不存在错误，避免暴露跨课程或未发布资源。 */
    static RagError notFound() {
        return new RagError(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "请求的课程或检索资源不存在。");
    }

    /** 将 RAG 模块异常映射为 RFC 9457 标准问题详情，优先级高于全局兜底处理器。 */
    @Order(Ordered.HIGHEST_PRECEDENCE)
    @RestControllerAdvice(basePackageClasses = RagError.class)
    static class Handler {
        /** 构造带请求标识的错误响应，隐藏内部实现细节。 */
        @ExceptionHandler(RagError.class)
        ResponseEntity<ProblemDetail> handle(RagError ex, HttpServletRequest request) {
            return GlobalExceptionHandler.buildProblem(
                    ex.status,
                    ex.code.toLowerCase(Locale.ROOT).replace('_', '-'),
                    "检索操作未完成",
                    ex.getMessage(),
                    ex.code,
                    RequestIdFilter.currentRequestId(request)
            );
        }
    }
}

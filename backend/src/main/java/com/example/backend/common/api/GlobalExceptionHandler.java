package com.example.backend.common.api;

import com.example.backend.common.web.AiRateLimitException;
import com.example.backend.common.web.RequestIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 全局异常处理器：按 RFC 9457 返回 application/problem+json，不暴露内部堆栈。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /** 将 AI 用户级配额超限或全局并发过载异常转换为标准 429/503 问题详情并附带 Retry-After 响应头。 */
    @ExceptionHandler(AiRateLimitException.class)
    public ResponseEntity<ProblemDetail> handleAiRateLimit(
            AiRateLimitException ex,
            HttpServletRequest request
    ) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(ex.getStatus(), ex.getMessage());
        problem.setType(URI.create("urn:learning:problem:ai-rate-limited"));
        problem.setTitle(ex.getTitle());
        problem.setProperty("code", ex.getCode());
        problem.setProperty("requestId", RequestIdFilter.currentRequestId(request));
        return ResponseEntity.status(ex.getStatus())
                .header(HttpHeaders.RETRY_AFTER, Long.toString(ex.getRetryAfterSeconds()))
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }

    /** 将内部服务鉴权异常转换成标准问题详情。 */
    @ExceptionHandler(InternalAuthException.class)
    public ResponseEntity<ProblemDetail> handleInternalAuth(
            InternalAuthException ex,
            HttpServletRequest request
    ) {
        return buildProblem(
                ex.getStatus(),
                "internal-auth-failed",
                ex.getTitle(),
                ex.getMessage(),
                ex.getCode(),
                RequestIdFilter.currentRequestId(request)
        );
    }

    /** 返回请求字段校验失败的统一响应，并附带字段级错误明细。 */
    @ExceptionHandler(org.springframework.web.bind.MethodArgumentNotValidException.class)
    public ResponseEntity<ProblemDetail> invalidFields(
            org.springframework.web.bind.MethodArgumentNotValidException ex,
            HttpServletRequest request
    ) {
        ResponseEntity<ProblemDetail> response = buildProblem(
                HttpStatus.UNPROCESSABLE_ENTITY,
                "validation-failed",
                "输入内容有误",
                "请检查必填字段及输入长度。",
                "VALIDATION_FAILED",
                RequestIdFilter.currentRequestId(request)
        );
        List<Map<String, String>> fieldErrors = ex.getBindingResult().getFieldErrors().stream()
                .map(error -> {
                    Map<String, String> item = new LinkedHashMap<>();
                    item.put("field", error.getField());
                    item.put("message", error.getDefaultMessage() == null ? "字段校验未通过" : error.getDefaultMessage());
                    return item;
                })
                .toList();
        if (!fieldErrors.isEmpty() && response.getBody() != null) {
            response.getBody().setProperty("fieldErrors", fieldErrors);
        }
        return response;
    }

    /** 返回 JSON 缺失或格式有误时的统一响应。 */
    @ExceptionHandler(org.springframework.http.converter.HttpMessageNotReadableException.class)
    public ResponseEntity<ProblemDetail> invalidJson(HttpServletRequest request) {
        return buildProblem(HttpStatus.BAD_REQUEST, "invalid-request", "请求格式有误",
                "请提交有效的 JSON 内容。", "INVALID_REQUEST", RequestIdFilter.currentRequestId(request));
    }

    /** 拒绝超过服务器上传请求限制的文件。 */
    @ExceptionHandler(org.springframework.web.multipart.MaxUploadSizeExceededException.class)
    public ResponseEntity<ProblemDetail> payloadTooLarge(HttpServletRequest request) {
        return buildProblem(HttpStatus.PAYLOAD_TOO_LARGE, "payload-too-large", "上传文件过大",
                "文件大小或请求大小超过当前限制。", "PAYLOAD_TOO_LARGE", RequestIdFilter.currentRequestId(request));
    }

    /** 返回意外异常的通用错误及请求标识，并在服务端留存完整堆栈以便排查。 */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ProblemDetail> handleUnexpected(
            Exception ex,
            HttpServletRequest request
    ) {
        String requestId = RequestIdFilter.currentRequestId(request);
        log.error("Unhandled exception requestId={} method={} uri={}",
                requestId, request.getMethod(), request.getRequestURI(), ex);
        return buildProblem(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "internal-error",
                "服务内部错误",
                "请求处理失败，请携带 requestId 排查日志。",
                "INTERNAL_ERROR",
                requestId
        );
    }

    /** 组装 RFC 9457 问题详情及其业务错误码。 */
    public static ResponseEntity<ProblemDetail> buildProblem(
            HttpStatus status,
            String problemType,
            String title,
            String detail,
            String code,
            String requestId
    ) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setType(URI.create("urn:learning:problem:" + problemType));
        problem.setTitle(title);
        problem.setProperty("code", code);
        problem.setProperty("requestId", requestId);
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }
}

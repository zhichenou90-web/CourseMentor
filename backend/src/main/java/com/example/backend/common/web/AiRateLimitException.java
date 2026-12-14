package com.example.backend.common.web;

import org.springframework.http.HttpStatus;

/**
 * 表示 AI 请求触发用户级频率配额或全局并发上限时的受控限流异常。
 */
public class AiRateLimitException extends RuntimeException {
    private final HttpStatus status;
    private final String code;
    private final String title;
    private final long retryAfterSeconds;

    /** 构造包含 HTTP 状态码、业务错误码及建议等待秒数的 AI 限流异常。 */
    public AiRateLimitException(HttpStatus status, String code, String title, String message, long retryAfterSeconds) {
        super(message);
        this.status = status;
        this.code = code;
        this.title = title;
        this.retryAfterSeconds = Math.max(1L, retryAfterSeconds);
    }

    /** 返回映射后的 HTTP 状态（429 或 503）。 */
    public HttpStatus getStatus() {
        return status;
    }

    /** 返回标准业务错误码（AI_RATE_LIMITED 或 AI_OVERLOADED）。 */
    public String getCode() {
        return code;
    }

    /** 返回适合前端展示的中文错误标题。 */
    public String getTitle() {
        return title;
    }

    /** 返回建议客户端等待重试的秒数。 */
    public long getRetryAfterSeconds() {
        return retryAfterSeconds;
    }
}

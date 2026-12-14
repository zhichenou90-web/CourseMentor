package com.example.backend.common.api;

import org.springframework.http.HttpStatus;

/**
 * 内部接口服务鉴权异常。
 */
public class InternalAuthException extends RuntimeException {

    private final HttpStatus status;
    private final String code;
    private final String title;

    /** 保存内部鉴权失败的 HTTP 状态、错误码、标题和原因。 */
    public InternalAuthException(HttpStatus status, String code, String title, String detail) {
        super(detail);
        this.status = status;
        this.code = code;
        this.title = title;
    }

    /** 返回对应的 HTTP 状态。 */
    public HttpStatus getStatus() {
        return status;
    }

    /** 返回客户端可识别的鉴权错误码。 */
    public String getCode() {
        return code;
    }

    /** 返回问题详情的标题。 */
    public String getTitle() {
        return title;
    }
}

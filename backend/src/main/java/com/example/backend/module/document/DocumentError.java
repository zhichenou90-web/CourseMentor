package com.example.backend.module.document;

import org.springframework.http.HttpStatus;

/** 表示资料操作或任务校验未通过的业务错误。 */
final class DocumentError extends RuntimeException {
    final HttpStatus status;
    final String code;

    /** 携带标准错误响应需要的状态、代码和说明。 */
    DocumentError(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    /** 以相同响应处理不存在与不在当前课程范围内的记录。 */
    static DocumentError missing() {
        return new DocumentError(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "当前课程下找不到该资料、版本或任务。");
    }

    /** 返回旧任务尝试、版本或租约已失效时的冲突。 */
    static DocumentError stale() {
        return new DocumentError(HttpStatus.CONFLICT, "STALE_JOB_ATTEMPT", "该资料任务尝试或版本已经失效。");
    }
}

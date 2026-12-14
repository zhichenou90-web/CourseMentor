package com.example.backend.module.plan;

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

/** 承载个性化学习计划草案校验、签名确认、唯一有效计划冲突与任务状态变更的受控异常。 */
public class PlanError extends RuntimeException {
    final HttpStatus status;
    final String code;
    final String title;
    final String activePlanId;

    /** 创建包含可选冲突计划标识的业务异常。 */
    public PlanError(HttpStatus status, String code, String title, String message, String activePlanId) {
        super(message);
        this.status = status;
        this.code = code;
        this.title = title;
        this.activePlanId = activePlanId;
    }

    /** 创建普通学习计划业务异常。 */
    public PlanError(HttpStatus status, String code, String title, String message) {
        this(status, code, title, message, null);
    }

    /** 使用默认标题创建异常。 */
    public PlanError(HttpStatus status, String code, String message) {
        this(status, code, "学习计划操作未完成", message, null);
    }

    /** 返回统一资源不存在异常，避免暴露非本人或草稿课程资源。 */
    public static PlanError notFound() {
        return new PlanError(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "资源不存在", "请求的课程、计划或任务不存在。");
    }

    /** 返回缺少幂等键异常。 */
    public static PlanError missingIdempotencyKey() {
        return new PlanError(HttpStatus.BAD_REQUEST, "MISSING_IDEMPOTENCY_KEY", "缺少幂等键", "请提供有效的 Idempotency-Key 请求头。");
    }

    /** 返回同键不同内容的幂等冲突异常。 */
    public static PlanError idempotencyConflict() {
        return new PlanError(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT", "幂等键冲突", "同一 Idempotency-Key 已用于其他请求内容。");
    }

    /** 返回已有有效计划冲突异常，并附带占用名额的计划标识。 */
    public static PlanError activePlanExists(String activePlanId) {
        return new PlanError(HttpStatus.CONFLICT, "ACTIVE_PLAN_EXISTS", "已有有效计划",
                "请先完成当前计划，或在计划到期后保存新的计划。", activePlanId);
    }

    /** 将学习计划异常映射为 RFC 9457 标准问题详情，优先级高于全局兜底处理器。 */
    @Order(Ordered.HIGHEST_PRECEDENCE)
    @RestControllerAdvice(basePackageClasses = PlanError.class)
    static class Handler {
        /** 组装含稳定错误码、requestId 及可选 activePlanId 的标准错误响应。 */
        @ExceptionHandler(PlanError.class)
        ResponseEntity<ProblemDetail> handle(PlanError ex, HttpServletRequest request) {
            ResponseEntity<ProblemDetail> resp = GlobalExceptionHandler.buildProblem(
                    ex.status,
                    ex.code.toLowerCase(Locale.ROOT).replace('_', '-'),
                    ex.title,
                    ex.getMessage(),
                    ex.code,
                    RequestIdFilter.currentRequestId(request)
            );
            if (ex.activePlanId != null && resp.getBody() != null) {
                resp.getBody().setProperty("activePlanId", ex.activePlanId);
            }
            return resp;
        }
    }
}

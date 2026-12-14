package com.example.backend.module.plan;

import com.example.backend.common.api.ApiResponse;
import com.example.backend.common.web.RequestIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;

/** 提供学生端个性化学习计划草案生成、独立签名确认、历史查询、任务完成及操作回执查询接口。 */
@RestController
@RequestMapping("/api/v1/me/courses/{courseId}")
class StudentPlanController {
    private final LearningPlanService plans;

    /** 注入个性化学习计划服务。 */
    StudentPlanController(LearningPlanService plans) {
        this.plans = plans;
    }

    /** 同步请求 AI 生成当前课程的学习计划草案并附带服务端签名确认凭据（不写入正式表）。 */
    @PostMapping("/plan-drafts")
    ApiResponse<PlanData.PlanDraftResult> generateDraft(
            @PathVariable long courseId,
            @Valid @RequestBody(required = false) PlanData.PlanDraftRequest body,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            Principal student,
            HttpServletRequest request
    ) {
        String traceId = RequestIdFilter.currentRequestId(request);
        return ApiResponse.of(
                plans.generateDraft(Long.parseLong(student.getName()), courseId, body, idempotencyKey, traceId),
                traceId);
    }

    /** 校验签名凭据与单课程唯一有效计划名额后，事务保存正式学习计划与全部任务。 */
    @PostMapping("/plans")
    ResponseEntity<ApiResponse<PlanData.PlanView>> confirmPlan(
            @PathVariable long courseId,
            @Valid @RequestBody PlanData.ConfirmPlanRequest body,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            Principal student,
            HttpServletRequest request
    ) {
        String traceId = RequestIdFilter.currentRequestId(request);
        var saved = plans.confirmPlan(Long.parseLong(student.getName()), courseId, body, idempotencyKey, traceId);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(saved, traceId));
    }

    /** 分页读取本人在当前课程的全部学习计划（已下架课程返回只读历史）。 */
    @GetMapping("/plans")
    ApiResponse<PlanData.Page<PlanData.PlanView>> listPlans(
            @PathVariable long courseId,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize,
            Principal student,
            HttpServletRequest request
    ) {
        return ApiResponse.of(
                plans.listPlans(Long.parseLong(student.getName()), courseId, status, page, pageSize),
                RequestIdFilter.currentRequestId(request));
    }

    /** 读取单份学习计划详情及任务明细。 */
    @GetMapping("/plans/{planId}")
    ApiResponse<PlanData.PlanView> planDetail(
            @PathVariable long courseId,
            @PathVariable long planId,
            Principal student,
            HttpServletRequest request
    ) {
        return ApiResponse.of(
                plans.detail(Long.parseLong(student.getName()), courseId, planId),
                RequestIdFilter.currentRequestId(request));
    }

    /** 将指定学习任务标记为 COMPLETED，最后一项完成时自动完成所属计划。 */
    @PatchMapping("/plans/{planId}/tasks/{taskId}")
    ApiResponse<PlanData.UpdateTaskResult> completeTask(
            @PathVariable long courseId,
            @PathVariable long planId,
            @PathVariable long taskId,
            @Valid @RequestBody PlanData.UpdateTaskStatusRequest body,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            Principal student,
            HttpServletRequest request
    ) {
        String traceId = RequestIdFilter.currentRequestId(request);
        return ApiResponse.of(
                plans.completeTask(Long.parseLong(student.getName()), courseId, planId, taskId, body, idempotencyKey, traceId),
                traceId);
    }

    /** 按操作类型与原 Idempotency-Key 查询本人关键写入回执，支持超时后核对真实落库结果。 */
    @GetMapping("/operations")
    ApiResponse<PlanData.OperationReceiptView> queryOperation(
            @PathVariable long courseId,
            @RequestParam String type,
            @RequestParam("key") String requestKey,
            @RequestParam(required = false) Long conversationId,
            @RequestParam(required = false) Long planId,
            @RequestParam(required = false) Long taskId,
            Principal student,
            HttpServletRequest request
    ) {
        return ApiResponse.of(
                plans.queryOperation(Long.parseLong(student.getName()), courseId, type, requestKey, conversationId, planId, taskId),
                RequestIdFilter.currentRequestId(request));
    }
}

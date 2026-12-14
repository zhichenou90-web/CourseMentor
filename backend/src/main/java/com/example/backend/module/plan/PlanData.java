package com.example.backend.module.plan;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/** 定义个性化学习计划草案生成、签名确认、计划详情、任务进度及内部工具摘要模型。 */
public final class PlanData {
    /** 私有构造器，防止 DTO 命名空间类被实例化。 */
    private PlanData() {}

    /** 通用分页结构。 */
    public record Page<T>(List<T> items, int page, int pageSize, long total) {}

    /** 学生请求生成个性化学习计划草案的条件载荷。 */
    public record PlanDraftRequest(
            @Size(max = 500) String focus,
            LocalDate startDate,
            LocalDate endDate,
            @Min(15) @Max(480) Integer availableMinutesPerDay
    ) {}

    /** 计划草案的数据依据说明（区分课程目录或个人学习统计）。 */
    public record DraftBasis(
            String type,
            Instant from,
            Instant to,
            long validAttempts,
            String note
    ) {}

    /** 计划草案中的单条待确认学习任务。 */
    public record DraftTask(
            @NotBlank @Size(max = 255) String title,
            @NotNull LocalDate scheduledDate,
            @NotNull @Min(5) @Max(480) Integer estimatedMinutes,
            String knowledgePointId,
            String knowledgePointTitle
    ) {}

    /** 待学生预览与独立确认的结构化学习计划草案。 */
    public record PlanDraft(
            @NotBlank @Size(max = 128) String title,
            @NotNull LocalDate startDate,
            @NotNull LocalDate endDate,
            DraftBasis basis,
            @NotEmpty @Size(max = 40) List<@Valid DraftTask> tasks
    ) {}

    /** 生成计划草案的公开响应，携带服务端签名凭据与确认幂等键。 */
    public record PlanDraftResult(
            String outcome,
            String message,
            PlanDraft draft,
            String draftToken,
            String confirmationKey,
            Instant expiresAt,
            boolean hasActivePlan,
            String activePlanId
    ) {}

    /** 学生在页面预览后发起独立确认保存计划的请求体。 */
    public record ConfirmPlanRequest(
            @NotNull @Valid PlanDraft draft,
            @NotBlank String draftToken
    ) {}

    /** 已正式保存的学习任务视图。 */
    public record PlanTaskView(
            String taskId,
            String knowledgePointId,
            String knowledgePointTitle,
            String title,
            LocalDate scheduledDate,
            int estimatedMinutes,
            int sortOrder,
            String status,
            Instant completedAt
    ) {}

    /** 已正式保存的学习计划视图（列表与详情复用，详情包含 tasks 列表）。 */
    public record PlanView(
            String planId,
            String courseId,
            String title,
            LocalDate startDate,
            LocalDate endDate,
            String status,
            Instant confirmedAt,
            boolean readOnly,
            int totalTasks,
            int completedTasks,
            List<PlanTaskView> tasks
    ) {}

    /** 更新学习任务状态的请求体（首版仅允许流转为 COMPLETED）。 */
    public record UpdateTaskStatusRequest(@NotBlank String status) {}

    /** 更新学习任务状态后的联动结果，返回任务与所属计划的最新状态。 */
    public record UpdateTaskResult(
            PlanTaskView task,
            String planId,
            String planStatus,
            int totalTasks,
            int completedTasks
    ) {}

    /** 供 FastAPI 内部工具查询当前课程有效计划概况的精简投影。 */
    public record PlanSummaryForAgent(
            String courseId,
            ActivePlanBrief activePlan
    ) {}

    /** 当前有效计划的最小摘要，供 Agent 避免生成重复计划。 */
    public record ActivePlanBrief(
            String planId,
            String title,
            LocalDate startDate,
            LocalDate endDate,
            String status,
            int totalTasks,
            int completedTasks
    ) {}

    /** 面向前端超时核对的操作回执视图。 */
    public record OperationReceiptView(
            String operationId,
            String state,
            String resultResourceId,
            String errorCode
    ) {}
}

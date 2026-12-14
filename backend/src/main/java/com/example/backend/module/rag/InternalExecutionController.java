package com.example.backend.module.rag;

import com.example.backend.common.api.ApiResponse;
import com.example.backend.common.web.RequestIdFilter;
import com.example.backend.module.chat.ChatData;
import com.example.backend.module.chat.ChatService;
import com.example.backend.module.plan.LearningPlanService;
import com.example.backend.module.plan.PlanData;
import com.example.backend.module.question.QuestionData;
import com.example.backend.module.question.StudentPracticeService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;

/** 供 FastAPI 在有效执行凭据内回查课程检索范围、BM25 语料、证据状态、受权图示、同会话消息与学情摘要的内部接口。 */
@RestController
@RequestMapping("/internal/v1/executions/{executionId}")
class InternalExecutionController {
    private final ExecutionRegistry registry;
    private final RagEvidenceService evidence;
    private final StudentPracticeService practice;
    private final ChatService chat;
    private final LearningPlanService plans;

    /** 注入执行凭据注册表、证据查询服务、学生练习学情服务、会话消息服务与学习计划服务。 */
    InternalExecutionController(
            ExecutionRegistry registry,
            RagEvidenceService evidence,
            StudentPracticeService practice,
            ChatService chat,
            LearningPlanService plans
    ) {
        this.registry = registry;
        this.evidence = evidence;
        this.practice = practice;
        this.chat = chat;
        this.plans = plans;
    }

    /** 返回限定两路召回的课程有效资料版本和 scopeRevision。 */
    @GetMapping("/retrieval-scope")
    ApiResponse<RagData.RetrievalScope> scope(
            @PathVariable String executionId,
            @RequestHeader(name = ExecutionRegistry.TOKEN_HEADER, required = false) String token,
            @RequestParam(required = false) Long chapterId,
            HttpServletRequest request
    ) {
        var exec = registry.verify(executionId, token, "retrieval_scope");
        Long effectiveChapter = exec.chapterId() != null ? exec.chapterId() : chapterId;
        boolean studentEntry = !"ADMIN".equals(exec.actorRole());
        var result = evidence.retrievalScope(exec.courseId(), effectiveChapter, exec.knowledgePointId(), studentEntry);
        return ApiResponse.of(result, RequestIdFilter.currentRequestId(request));
    }

    /** 游标分页提供课程有效切片语料，用于 FastAPI 构建或刷新本地 BM25 索引。 */
    @GetMapping("/retrieval-chunks")
    ApiResponse<RagData.RetrievalChunksPage> chunks(
            @PathVariable String executionId,
            @RequestHeader(name = ExecutionRegistry.TOKEN_HEADER, required = false) String token,
            @RequestParam String scopeRevision,
            @RequestParam(required = false) Long chapterId,
            @RequestParam(required = false) Long cursor,
            @RequestParam(defaultValue = "200") int limit,
            HttpServletRequest request
    ) {
        var exec = registry.verify(executionId, token, "retrieval_chunks");
        Long effectiveChapter = exec.chapterId() != null ? exec.chapterId() : chapterId;
        var page = evidence.retrievalChunks(exec, effectiveChapter, scopeRevision, cursor, limit);
        return ApiResponse.of(page, RequestIdFilter.currentRequestId(request));
    }

    /** 批量复核召回候选的课程归属、发布状态与授权范围，返回正文与排除明细。 */
    @PostMapping("/evidence-resolution")
    ApiResponse<RagData.EvidenceResolutionResponse> resolve(
            @PathVariable String executionId,
            @RequestHeader(name = ExecutionRegistry.TOKEN_HEADER, required = false) String token,
            @Valid @RequestBody RagData.EvidenceResolutionRequest body,
            HttpServletRequest request
    ) {
        var exec = registry.verify(executionId, token, "evidence_resolution");
        var resolved = evidence.resolveEvidence(exec, body);
        return ApiResponse.of(resolved, RequestIdFilter.currentRequestId(request));
    }

    /** 按页级锚点查询目标物理页内已发布、已审核且启用的切片原文与关联图示。 */
    @GetMapping("/page-evidence")
    ApiResponse<List<RagData.ResolvedEvidence>> pageEvidence(
            @PathVariable String executionId,
            @RequestHeader(name = ExecutionRegistry.TOKEN_HEADER, required = false) String token,
            @RequestParam long versionId,
            @RequestParam int pdfPage,
            HttpServletRequest request
    ) {
        var exec = registry.verify(executionId, token, "evidence_resolution");
        return ApiResponse.of(evidence.pageEvidence(exec, versionId, pdfPage), RequestIdFilter.currentRequestId(request));
    }

    /** 按需向在线多模态流程提供获准外发的同版图示裁片。 */
    @GetMapping("/evidence-images/{assetId}")
    ResponseEntity<Resource> image(
            @PathVariable String executionId,
            @PathVariable long assetId,
            @RequestHeader(name = ExecutionRegistry.TOKEN_HEADER, required = false) String token
    ) {
        var exec = registry.verify(executionId, token, "evidence_images");
        var file = evidence.evidenceImage(exec, assetId);
        return ResponseEntity.ok()
                .contentType(file.mediaType())
                .cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff")
                .body(file.resource());
    }

    /** 向在线 Agent 提供当前已发布课程的有效章节与知识点目录。 */
    @GetMapping("/course-outline")
    ApiResponse<List<QuestionData.OutlineChapterView>> courseOutline(
            @PathVariable String executionId,
            @RequestHeader(name = ExecutionRegistry.TOKEN_HEADER, required = false) String token,
            @RequestParam(required = false) Long chapterId,
            HttpServletRequest request
    ) {
        var exec = registry.verify(executionId, token, "course_outline");
        Long effectiveChapter = exec.chapterId() != null ? exec.chapterId() : chapterId;
        return ApiResponse.of(
                practice.courseOutlineForAgent(exec.courseId(), effectiveChapter),
                RequestIdFilter.currentRequestId(request));
    }

    /** 按与学生端完全一致的统计口径向在线 Agent 提供本人当前课程学习统计。 */
    @GetMapping("/learning-statistics")
    ApiResponse<QuestionData.LearningStatsView> learningStatistics(
            @PathVariable String executionId,
            @RequestHeader(name = ExecutionRegistry.TOKEN_HEADER, required = false) String token,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(required = false) Long knowledgePointId,
            HttpServletRequest request
    ) {
        var exec = registry.verify(executionId, token, "learning_statistics");
        return ApiResponse.of(
                practice.statistics(exec.actorId(), exec.courseId(), parseOptionalInstant(from),
                        parseOptionalInstant(to), null, knowledgePointId),
                RequestIdFilter.currentRequestId(request));
    }

    /** 向在线 Agent 提供本人当前课程的最小化错题摘要（不默认暴露标准答案和完整解析）。 */
    @GetMapping("/wrong-question-summaries")
    ApiResponse<List<QuestionData.WrongQuestionAgentSummary>> wrongQuestionSummaries(
            @PathVariable String executionId,
            @RequestHeader(name = ExecutionRegistry.TOKEN_HEADER, required = false) String token,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(required = false) Long knowledgePointId,
            @RequestParam(defaultValue = "20") int limit,
            HttpServletRequest request
    ) {
        var exec = registry.verify(executionId, token, "wrong_question_summaries");
        return ApiResponse.of(
                practice.wrongQuestionSummariesForAgent(exec.actorId(), exec.courseId(),
                        parseOptionalInstant(from), parseOptionalInstant(to), knowledgePointId, limit),
                RequestIdFilter.currentRequestId(request));
    }

    /** 向在线 Agent 提供本人同会话中的指定消息原文与即时题结构，跨会话一律返回 404。 */
    @GetMapping("/conversation-messages/{messageId}")
    ApiResponse<ChatData.InternalMessageView> conversationMessage(
            @PathVariable String executionId,
            @PathVariable long messageId,
            @RequestHeader(name = ExecutionRegistry.TOKEN_HEADER, required = false) String token,
            HttpServletRequest request
    ) {
        var exec = registry.verify(executionId, token, "conversation_messages");
        if (exec.conversationId() == null) {
            throw new RagError(HttpStatus.FORBIDDEN, "TOOL_NOT_ALLOWED", "当前执行未绑定会话上下文。");
        }
        return ApiResponse.of(
                chat.loadMessageForAgent(exec.actorId(), exec.courseId(), exec.conversationId(), messageId),
                RequestIdFilter.currentRequestId(request));
    }

    /** 向在线 Agent 提供当前学生在本课程的有效学习计划概况，无有效计划时返回 activePlan=null。 */
    @GetMapping("/plan-summary")
    ApiResponse<PlanData.PlanSummaryForAgent> planSummary(
            @PathVariable String executionId,
            @RequestHeader(name = ExecutionRegistry.TOKEN_HEADER, required = false) String token,
            HttpServletRequest request
    ) {
        var exec = registry.verify(executionId, token, "plan_summary");
        return ApiResponse.of(
                plans.planSummaryForAgent(exec.actorId(), exec.courseId()),
                RequestIdFilter.currentRequestId(request));
    }

    /** 解析可选的 ISO-8601 时间参数，非法格式返回 422。 */
    private static Instant parseOptionalInstant(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return Instant.parse(raw.strip());
        } catch (DateTimeParseException ex) {
            throw new RagError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "时间参数格式无效。");
        }
    }
}

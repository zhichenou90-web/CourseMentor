package com.example.backend.module.plan;

import com.example.backend.common.web.AiTrafficGuard;
import com.example.backend.common.web.RequestIdFilter;
import com.example.backend.config.AppProperties;
import com.example.backend.module.rag.ExecutionRegistry;
import com.example.backend.module.rag.RagData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Date;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** 管理个性化学习计划草案调用、HMAC 签发、独立确认事务落库、单课唯一有效计划与任务完成联动。 */
@Service
public class LearningPlanService {
    private static final Logger log = LoggerFactory.getLogger(LearningPlanService.class);
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
    private static final int MAX_PAGE_SIZE = 50;
    private static final Set<String> PLAN_DRAFT_TOOLS = Set.of(
            "course_outline", "learning_statistics", "wrong_question_summaries", "plan_summary"
    );

    private final JdbcTemplate db;
    private final PlanDraftSigner signer;
    private final ExecutionRegistry registry;
    private final RestClient aiClient;
    private final AiTrafficGuard aiGuard;
    private final AppProperties properties;
    private final ObjectMapper json;

    /** 注入数据源、草案签名器、在线执行凭据注册表、AI 流量防护器与 AI HTTP 客户端。 */
    public LearningPlanService(
            JdbcTemplate db,
            PlanDraftSigner signer,
            ExecutionRegistry registry,
            @Qualifier("aiExecutionRestClient") RestClient aiClient,
            AiTrafficGuard aiGuard,
            AppProperties properties,
            ObjectMapper json
    ) {
        this.db = db;
        this.signer = signer;
        this.registry = registry;
        this.aiClient = aiClient;
        this.aiGuard = aiGuard;
        this.properties = properties;
        this.json = json;
    }

    /** 请求 FastAPI 为当前学生在已发布课程生成结构化计划草案并签发短期确认凭据（已有有效计划仍允许预览）。 */
    public PlanData.PlanDraftResult generateDraft(
            long studentId, long courseId, PlanData.PlanDraftRequest req, String idempotencyKey, String traceId
    ) {
        requireIdempotencyKey(idempotencyKey);
        requirePublishedCourse(courseId);

        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        LocalDate start = (req != null && req.startDate() != null) ? req.startDate() : today;
        LocalDate end = (req != null && req.endDate() != null) ? req.endDate() : start.plusDays(6);
        int minsPerDay = (req != null && req.availableMinutesPerDay() != null) ? req.availableMinutesPerDay() : 45;
        String focus = (req != null && req.focus() != null) ? req.focus().strip() : "";
        if (end.isBefore(start)) {
            throw new PlanError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "计划结束日期不能早于开始日期。");
        }
        if (end.isBefore(today)) {
            throw new PlanError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "计划结束日期不能早于今天。");
        }
        if (start.plusDays(60).isBefore(end)) {
            throw new PlanError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "首版单份学习计划周期不超过 60 天。");
        }

        String scope = "course:" + courseId + ":plan-draft";
        String digest = digestJson(Map.of(
                "focus", focus, "startDate", start.toString(), "endDate", end.toString(), "mins", minsPerDay));
        String cached = findReceipt(studentId, scope, "PLAN_DRAFT", idempotencyKey, digest);
        if (cached != null) return json.readValue(cached, PlanData.PlanDraftResult.class);

        // 先刷新并查询当前是否存在占用名额的有效计划，供页面展示提示
        syncPlanStates(studentId, courseId, today);
        PlanData.ActivePlanBrief activeBrief = findActivePlan(studentId, courseId, today);

        var exec = registry.issue("PLAN_DRAFT", studentId, "STUDENT", courseId, null, null,
                PLAN_DRAFT_TOOLS, "plan-draft", 90);
        JsonNode aiData;
        try (var ignoredPermit = aiGuard.acquire(studentId)) {
            var execCtx = new RagData.ExecutionContext(
                    exec.executionId(), exec.entry(), Long.toString(courseId), "STUDENT",
                    null, null, exec.deadlineAt(), List.copyOf(exec.allowedTools()), exec.scopeRevision());
            Map<String, Object> input = new LinkedHashMap<>();
            input.put("focus", focus);
            input.put("startDate", start.toString());
            input.put("endDate", end.toString());
            input.put("availableMinutesPerDay", minsPerDay);
            Map<String, Object> payload = Map.of("context", execCtx, "input", input);

            String raw = aiClient.post()
                    .uri("/internal/v1/agent/executions")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + properties.getAi().getOutboundToken())
                    .header(ExecutionRegistry.TOKEN_HEADER, exec.token())
                    .header(RequestIdFilter.HEADER_NAME, traceId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve()
                    .body(String.class);
            if (raw == null || raw.isBlank()) {
                throw new PlanError(HttpStatus.BAD_GATEWAY, "AI_BAD_RESPONSE", "AI 服务未返回有效计划草案。");
            }
            JsonNode tree = json.readTree(raw);
            aiData = tree.has("data") ? tree.get("data") : tree;
        } catch (ResourceAccessException ex) {
            boolean timeout = isTimeout(ex);
            log.warn("Plan draft call transport error requestId={} courseId={} timeout={}", traceId, courseId, timeout);
            throw new PlanError(
                    timeout ? HttpStatus.GATEWAY_TIMEOUT : HttpStatus.SERVICE_UNAVAILABLE,
                    timeout ? "AI_TIMEOUT" : "DEPENDENCY_UNAVAILABLE",
                    timeout ? "计划草案生成超时，请稍后重试。" : "AI 计划服务暂不可用，请检查 AI 服务状态。"
            );
        } catch (RestClientException ex) {
            if (isTimeout(ex)) {
                log.warn("Plan draft read timeout requestId={} courseId={}", traceId, courseId);
                throw new PlanError(HttpStatus.GATEWAY_TIMEOUT, "AI_TIMEOUT", "计划草案生成超时，请稍后重试。");
            }
            log.warn("Plan draft downstream error requestId={} courseId={} err={}", traceId, courseId, ex.getClass().getSimpleName());
            throw new PlanError(HttpStatus.BAD_GATEWAY, "AI_BAD_RESPONSE", "计划草案生成失败，请稍后重试。");
        } finally {
            registry.revoke(exec.executionId());
        }

        String outcome = aiData.path("outcome").asString("ANSWERED");
        String message = aiData.path("answer").asString("");
        JsonNode draftNode = aiData.get("planDraft");
        if (draftNode == null || draftNode.isNull()) {
            return new PlanData.PlanDraftResult(
                    outcome, message.isBlank() ? "当前未能生成可用计划草案，请补充学习目标后重试。" : message,
                    null, null, null, null, activeBrief != null, activeBrief == null ? null : activeBrief.planId()
            );
        }

        PlanData.PlanDraft draft = normalizeAndValidateDraft(courseId, json.treeToValue(draftNode, PlanData.PlanDraft.class));
        String confirmationKey = "plan-confirm-" + UUID.randomUUID();
        PlanDraftSigner.SignedDraft signed = signer.sign(studentId, courseId, draft, confirmationKey);
        var result = new PlanData.PlanDraftResult(
                outcome,
                message.isBlank() ? "已生成个性化学习计划草案，请核对任务后点击保存生效。" : message,
                draft,
                signed.token(),
                confirmationKey,
                signed.expiresAt(),
                activeBrief != null,
                activeBrief == null ? null : activeBrief.planId()
        );
        try {
            saveReceipt(studentId, scope, "PLAN_DRAFT", idempotencyKey, digest, confirmationKey, json.writeValueAsString(result));
            return result;
        } catch (DuplicateKeyException ex) {
            String raced = findReceipt(studentId, scope, "PLAN_DRAFT", idempotencyKey, digest);
            if (raced != null) {
                return json.readValue(raced, PlanData.PlanDraftResult.class);
            }
            throw PlanError.idempotencyConflict();
        }
    }

    /** 校验签名凭据并按「每生每课最多一份有效计划」事务串行落库学习计划及全部任务（使用 READ_COMMITTED + 当前读避免并发快照竞态）。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PlanData.PlanView confirmPlan(
            long studentId, long courseId, PlanData.ConfirmPlanRequest req, String idempotencyKey, String traceId
    ) {
        requireIdempotencyKey(idempotencyKey);
        String scope = "course:" + courseId + ":plan-confirm";
        String digest = signer.digestDraft(req.draft());

        // 1. 行级锁定当前学生记录以串行化同一学生的并发计划确认，严格保证单课唯一有效计划
        db.queryForList("SELECT id FROM app_user WHERE id = ? FOR UPDATE", Long.class, studentId);

        // 2. 幂等回执查询先于凭据有效期判定，保障超时重放能拿到已保存结果
        String cached = findReceipt(studentId, scope, "PLAN_CONFIRM", idempotencyKey, digest);
        if (cached != null) return json.readValue(cached, PlanData.PlanView.class);

        // 3. 校验签名凭据、课程状态及草案结构合法性
        signer.verify(studentId, courseId, req.draft(), req.draftToken(), idempotencyKey);
        requirePublishedCourse(courseId);
        PlanData.PlanDraft clean = normalizeAndValidateDraft(courseId, req.draft());

        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        syncPlanStates(studentId, courseId, today);
        PlanData.ActivePlanBrief active = findActivePlan(studentId, courseId, today);
        if (active != null) {
            throw PlanError.activePlanExists(active.planId());
        }

        String initialStatus = today.isBefore(clean.startDate()) ? "SCHEDULED" : "ACTIVE";
        Instant now = Instant.now();
        long planId = insertId("""
                INSERT INTO learning_plan(student_id, course_id, title, start_date, end_date, status, confirmed_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, studentId, courseId, clean.title(), Date.valueOf(clean.startDate()),
                Date.valueOf(clean.endDate()), initialStatus, Timestamp.from(now));

        int order = 1;
        for (PlanData.DraftTask task : clean.tasks()) {
            Long kpId = (task.knowledgePointId() == null || task.knowledgePointId().isBlank())
                    ? null : Long.parseLong(task.knowledgePointId());
            db.update("""
                    INSERT INTO learning_plan_task(student_id, course_id, plan_id, knowledge_point_id,
                      title, scheduled_date, estimated_minutes, sort_order, status)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'PENDING')
                    """, studentId, courseId, planId, kpId, task.title(),
                    Date.valueOf(task.scheduledDate()), task.estimatedMinutes(), order++);
        }

        PlanData.PlanView saved = detail(studentId, courseId, planId);
        saveReceipt(studentId, scope, "PLAN_CONFIRM", idempotencyKey, digest, Long.toString(planId), json.writeValueAsString(saved));
        audit(studentId, courseId, "PLAN_CONFIRM", "LEARNING_PLAN", Long.toString(planId), traceId);
        return saved;
    }

    /** 分页读取本人在指定课程的历史与当前学习计划列表（课程下架时返回只读历史，草稿课程返回 404）。 */
    @Transactional
    public PlanData.Page<PlanData.PlanView> listPlans(long studentId, long courseId, String statusFilter, int page, int pageSize) {
        String courseStatus = loadCourseStatus(courseId);
        if (courseStatus == null || "DRAFT".equals(courseStatus)) throw PlanError.notFound();
        boolean readOnly = !"PUBLISHED".equals(courseStatus);

        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        syncPlanStates(studentId, courseId, today);

        int safePage = Math.max(1, page);
        int safeSize = Math.max(1, Math.min(pageSize, MAX_PAGE_SIZE));
        String cleanStatus = statusFilter == null || statusFilter.isBlank() ? null : statusFilter.strip().toUpperCase(Locale.ROOT);

        Long total = db.queryForObject("""
                SELECT COUNT(*) FROM learning_plan
                WHERE student_id = ? AND course_id = ? AND (? IS NULL OR status = ?)
                """, Long.class, studentId, courseId, cleanStatus, cleanStatus);
        long totalCount = total == null ? 0L : total;
        if (totalCount == 0L) {
            return new PlanData.Page<>(List.of(), safePage, safeSize, 0L);
        }

        List<PlanData.PlanView> items = db.query("""
                SELECT p.id, p.course_id, p.title, p.start_date, p.end_date, p.status, p.confirmed_at,
                  (SELECT COUNT(*) FROM learning_plan_task t WHERE t.plan_id = p.id) AS total_tasks,
                  (SELECT COUNT(*) FROM learning_plan_task t WHERE t.plan_id = p.id AND t.status = 'COMPLETED') AS done_tasks
                FROM learning_plan p
                WHERE p.student_id = ? AND p.course_id = ? AND (? IS NULL OR p.status = ?)
                ORDER BY p.confirmed_at DESC, p.id DESC
                LIMIT ? OFFSET ?
                """, (rs, n) -> new PlanData.PlanView(
                rs.getString("id"),
                rs.getString("course_id"),
                rs.getString("title"),
                rs.getDate("start_date").toLocalDate(),
                rs.getDate("end_date").toLocalDate(),
                rs.getString("status"),
                rs.getTimestamp("confirmed_at").toInstant(),
                readOnly,
                rs.getInt("total_tasks"),
                rs.getInt("done_tasks"),
                List.of()
        ), studentId, courseId, cleanStatus, cleanStatus, safeSize, (safePage - 1L) * safeSize);
        return new PlanData.Page<>(items, safePage, safeSize, totalCount);
    }

    /** 读取单份计划详情及按排序排列的全部任务明细（课程下架后以只读模式展示，草稿课程返回 404）。 */
    @Transactional
    public PlanData.PlanView detail(long studentId, long courseId, long planId) {
        String courseStatus = loadCourseStatus(courseId);
        if (courseStatus == null || "DRAFT".equals(courseStatus)) throw PlanError.notFound();
        boolean readOnly = !"PUBLISHED".equals(courseStatus);

        syncPlanStates(studentId, courseId, LocalDate.now(BUSINESS_ZONE));
        List<DbPlanRow> plans = db.query("""
                SELECT id, course_id, title, start_date, end_date, status, confirmed_at
                FROM learning_plan
                WHERE student_id = ? AND course_id = ? AND id = ?
                """, (rs, n) -> new DbPlanRow(
                rs.getLong("id"), rs.getLong("course_id"), rs.getString("title"),
                rs.getDate("start_date").toLocalDate(), rs.getDate("end_date").toLocalDate(),
                rs.getString("status"), rs.getTimestamp("confirmed_at").toInstant()
        ), studentId, courseId, planId);
        if (plans.isEmpty()) throw PlanError.notFound();
        DbPlanRow p = plans.get(0);

        List<PlanData.PlanTaskView> tasks = db.query("""
                SELECT t.id, t.knowledge_point_id, kp.title AS kp_title, t.title, t.scheduled_date,
                  t.estimated_minutes, t.sort_order, t.status, t.completed_at
                FROM learning_plan_task t
                LEFT JOIN knowledge_point kp ON kp.course_id = t.course_id AND kp.id = t.knowledge_point_id
                WHERE t.student_id = ? AND t.course_id = ? AND t.plan_id = ?
                ORDER BY t.sort_order ASC, t.id ASC
                """, (rs, n) -> new PlanData.PlanTaskView(
                rs.getString("id"),
                rs.getString("knowledge_point_id"),
                rs.getString("kp_title"),
                rs.getString("title"),
                rs.getDate("scheduled_date").toLocalDate(),
                rs.getInt("estimated_minutes"),
                rs.getInt("sort_order"),
                rs.getString("status"),
                rs.getTimestamp("completed_at") == null ? null : rs.getTimestamp("completed_at").toInstant()
        ), studentId, courseId, planId);

        int done = (int) tasks.stream().filter(t -> "COMPLETED".equals(t.status())).count();
        return new PlanData.PlanView(
                Long.toString(p.id()), Long.toString(p.courseId()), p.title(),
                p.startDate(), p.endDate(), p.status(), p.confirmedAt(),
                readOnly, tasks.size(), done, tasks
        );
    }

    /** 将计划内的单条学习任务标记为 COMPLETED；最后一项完成时同步将所属计划推进为 COMPLETED。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PlanData.UpdateTaskResult completeTask(
            long studentId, long courseId, long planId, long taskId,
            PlanData.UpdateTaskStatusRequest req, String idempotencyKey, String traceId
    ) {
        requireIdempotencyKey(idempotencyKey);
        if (!"COMPLETED".equalsIgnoreCase(req.status().strip())) {
            throw new PlanError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "首版仅支持将计划任务标记为 COMPLETED。");
        }
        requirePublishedCourse(courseId);
        List<DbPlanRow> locked = db.query("""
                SELECT id, course_id, title, start_date, end_date, status, confirmed_at
                FROM learning_plan
                WHERE student_id = ? AND course_id = ? AND id = ?
                FOR UPDATE
                """, (rs, n) -> new DbPlanRow(
                rs.getLong("id"), rs.getLong("course_id"), rs.getString("title"),
                rs.getDate("start_date").toLocalDate(), rs.getDate("end_date").toLocalDate(),
                rs.getString("status"), rs.getTimestamp("confirmed_at").toInstant()
        ), studentId, courseId, planId);
        if (locked.isEmpty()) throw PlanError.notFound();

        String scope = "course:" + courseId + ":plan:" + planId + ":task:" + taskId;
        String digest = digestJson(Map.of("status", "COMPLETED"));
        String cached = findReceipt(studentId, scope, "PLAN_TASK_UPDATE", idempotencyKey, digest);
        if (cached != null) return json.readValue(cached, PlanData.UpdateTaskResult.class);

        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        syncPlanStates(studentId, courseId, today);
        String latestPlanStatus = db.queryForObject(
                "SELECT status FROM learning_plan WHERE id = ?", String.class, planId);
        if ("EXPIRED".equals(latestPlanStatus)) {
            throw new PlanError(HttpStatus.CONFLICT, "PLAN_EXPIRED", "计划已到期", "该学习计划已到期，不能再修改任务状态。");
        }

        List<String> taskStatuses = db.queryForList("""
                SELECT status FROM learning_plan_task
                WHERE student_id = ? AND course_id = ? AND plan_id = ? AND id = ?
                FOR UPDATE
                """, String.class, studentId, courseId, planId, taskId);
        if (taskStatuses.isEmpty()) throw PlanError.notFound();

        if (!"COMPLETED".equals(taskStatuses.get(0))) {
            db.update("""
                    UPDATE learning_plan_task
                    SET status = 'COMPLETED', completed_at = UTC_TIMESTAMP(3), updated_at = UTC_TIMESTAMP(3)
                    WHERE student_id = ? AND course_id = ? AND plan_id = ? AND id = ?
                    """, studentId, courseId, planId, taskId);
        }

        Integer pendingCount = db.queryForObject("""
                SELECT COUNT(*) FROM learning_plan_task
                WHERE student_id = ? AND course_id = ? AND plan_id = ? AND status <> 'COMPLETED'
                """, Integer.class, studentId, courseId, planId);
        if (pendingCount != null && pendingCount == 0 && !"COMPLETED".equals(latestPlanStatus)) {
            db.update("UPDATE learning_plan SET status = 'COMPLETED', updated_at = UTC_TIMESTAMP(3) WHERE id = ?", planId);
        }

        PlanData.PlanView updatedPlan = detail(studentId, courseId, planId);
        PlanData.PlanTaskView updatedTask = updatedPlan.tasks().stream()
                .filter(t -> Long.toString(taskId).equals(t.taskId()))
                .findFirst().orElseThrow(PlanError::notFound);

        var result = new PlanData.UpdateTaskResult(
                updatedTask, updatedPlan.planId(), updatedPlan.status(),
                updatedPlan.totalTasks(), updatedPlan.completedTasks());
        saveReceipt(studentId, scope, "PLAN_TASK_UPDATE", idempotencyKey, digest, Long.toString(taskId), json.writeValueAsString(result));
        audit(studentId, courseId, "PLAN_TASK_COMPLETE", "LEARNING_PLAN_TASK", Long.toString(taskId), traceId);
        return result;
    }

    /** 供 FastAPI 在线工具查询当前学生在本课程的有效计划摘要（无有效计划返回 activePlan=null）。 */
    @Transactional
    public PlanData.PlanSummaryForAgent planSummaryForAgent(long studentId, long courseId) {
        if (loadCourseStatus(courseId) == null) throw PlanError.notFound();
        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        syncPlanStates(studentId, courseId, today);
        return new PlanData.PlanSummaryForAgent(Long.toString(courseId), findActivePlan(studentId, courseId, today));
    }

    /** 按本人、操作类型与幂等键查询关键写入的真实落库状态，供前端超时核对。 */
    public PlanData.OperationReceiptView queryOperation(
            long studentId, long courseId, String type, String requestKey, Long conversationId, Long planId, Long taskId
    ) {
        if (type == null || type.isBlank() || requestKey == null || requestKey.isBlank()) {
            throw new PlanError(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "请提供操作类型和原 Idempotency-Key。");
        }
        String cleanType = type.strip().toUpperCase(Locale.ROOT);
        String scope = switch (cleanType) {
            case "ANSWER_SUBMIT" -> "course:" + courseId + ":answer";
            case "CONVERSATION_CREATE" -> "course:" + courseId + ":conv-create";
            case "CONVERSATION_DELETE_BATCH" -> "course:" + courseId + ":conv-delete-batch";
            case "CHAT_TURN" -> {
                if (conversationId == null) throw new PlanError(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "查询问答轮次状态需提供 conversationId。");
                yield "course:" + courseId + ":conv:" + conversationId + ":turn";
            }
            case "PLAN_DRAFT" -> "course:" + courseId + ":plan-draft";
            case "PLAN_CONFIRM" -> "course:" + courseId + ":plan-confirm";
            case "PLAN_TASK_UPDATE" -> {
                if (planId == null || taskId == null) {
                    throw new PlanError(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "查询计划任务更新状态需提供 planId 与 taskId。");
                }
                yield "course:" + courseId + ":plan:" + planId + ":task:" + taskId;
            }
            default -> throw new PlanError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "不支持的操作类型：" + cleanType);
        };
        List<PlanData.OperationReceiptView> rows = db.query("""
                SELECT id, status, result_resource_id
                FROM operation_request
                WHERE actor_id = ? AND scope_key = ? AND operation_type = ? AND request_key = ?
                """, (rs, n) -> new PlanData.OperationReceiptView(
                rs.getString("id"), rs.getString("status"), rs.getString("result_resource_id"), null
        ), studentId, scope, cleanType, requestKey.strip());
        if (rows.isEmpty()) throw PlanError.notFound();
        return rows.get(0);
    }

    /** 校验并规整学习计划草案的标题、日期范围及每条任务与当前课程知识点的归属。 */
    private PlanData.PlanDraft normalizeAndValidateDraft(long courseId, PlanData.PlanDraft raw) {
        String title = raw.title().strip();
        if (title.isEmpty() || title.length() > 128) {
            throw new PlanError(HttpStatus.UNPROCESSABLE_ENTITY, "DRAFT_INVALID", "计划标题不能为空且不超过 128 字。");
        }
        if (raw.endDate().isBefore(raw.startDate())) {
            throw new PlanError(HttpStatus.UNPROCESSABLE_ENTITY, "DRAFT_INVALID", "计划结束日期不能早于开始日期。");
        }
        if (raw.endDate().isBefore(LocalDate.now(BUSINESS_ZONE))) {
            throw new PlanError(HttpStatus.UNPROCESSABLE_ENTITY, "DRAFT_INVALID", "计划结束日期不能早于今天。");
        }
        if (raw.tasks() == null || raw.tasks().isEmpty() || raw.tasks().size() > 40) {
            throw new PlanError(HttpStatus.UNPROCESSABLE_ENTITY, "DRAFT_INVALID", "学习计划必须包含 1 到 40 条学习任务。");
        }

        // 加载本课程所有有效知识点以便核验跨课程归属并补全标题
        Map<String, String> validKps = new HashMap<>();
        db.query("SELECT id, title FROM knowledge_point WHERE course_id = ? AND status = 'ACTIVE'",
                rs -> { validKps.put(rs.getString("id"), rs.getString("title")); }, courseId);

        List<PlanData.DraftTask> cleanTasks = new ArrayList<>();
        for (PlanData.DraftTask t : raw.tasks()) {
            String taskTitle = t.title().strip();
            if (taskTitle.isEmpty() || taskTitle.length() > 255) {
                throw new PlanError(HttpStatus.UNPROCESSABLE_ENTITY, "DRAFT_INVALID", "任务标题不能为空且不超过 255 字。");
            }
            if (t.scheduledDate().isBefore(raw.startDate()) || t.scheduledDate().isAfter(raw.endDate())) {
                throw new PlanError(HttpStatus.UNPROCESSABLE_ENTITY, "DRAFT_INVALID",
                        "任务「" + taskTitle + "」的安排日期超出了计划起止范围。");
            }
            if (t.estimatedMinutes() < 5 || t.estimatedMinutes() > 480) {
                throw new PlanError(HttpStatus.UNPROCESSABLE_ENTITY, "DRAFT_INVALID", "单条任务预计时长需在 5 至 480 分钟之间。");
            }
            String kpId = (t.knowledgePointId() == null || t.knowledgePointId().isBlank()) ? null : t.knowledgePointId().strip();
            String kpTitle = t.knowledgePointTitle();
            if (kpId != null) {
                if (!validKps.containsKey(kpId)) {
                    throw new PlanError(HttpStatus.UNPROCESSABLE_ENTITY, "DRAFT_INVALID",
                            "任务关联的知识点不存在、已停用或不属于当前课程。");
                }
                kpTitle = validKps.get(kpId);
            }
            cleanTasks.add(new PlanData.DraftTask(taskTitle, t.scheduledDate(), t.estimatedMinutes(), kpId, kpTitle));
        }
        return new PlanData.PlanDraft(title, raw.startDate(), raw.endDate(), raw.basis(), cleanTasks);
    }

    /** 仅当存在待迁移状态的计划记录时执行 UPDATE，减少读接口下的无效数据库写入。 */
    private void syncPlanStates(long studentId, long courseId, LocalDate today) {
        Date todaySql = Date.valueOf(today);
        Integer pending = db.queryForObject("""
                SELECT COUNT(*) FROM learning_plan
                WHERE student_id = ? AND course_id = ?
                  AND ((status IN ('SCHEDULED', 'ACTIVE') AND end_date < ?)
                    OR (status = 'SCHEDULED' AND start_date <= ? AND end_date >= ?))
                """, Integer.class, studentId, courseId, todaySql, todaySql, todaySql);
        if (pending == null || pending == 0) {
            return;
        }
        db.update("""
                UPDATE learning_plan
                SET status = 'EXPIRED', updated_at = UTC_TIMESTAMP(3)
                WHERE student_id = ? AND course_id = ?
                  AND status IN ('SCHEDULED', 'ACTIVE') AND end_date < ?
                """, studentId, courseId, todaySql);
        db.update("""
                UPDATE learning_plan
                SET status = 'ACTIVE', updated_at = UTC_TIMESTAMP(3)
                WHERE student_id = ? AND course_id = ?
                  AND status = 'SCHEDULED' AND start_date <= ? AND end_date >= ?
                """, studentId, courseId, todaySql, todaySql);
    }

    /** 查询当前占用名额的有效计划（未完成且未到期，含未到起始日的 SCHEDULED）。 */
    private PlanData.ActivePlanBrief findActivePlan(long studentId, long courseId, LocalDate today) {
        List<PlanData.ActivePlanBrief> rows = db.query("""
                SELECT p.id, p.title, p.start_date, p.end_date, p.status,
                  (SELECT COUNT(*) FROM learning_plan_task t WHERE t.plan_id = p.id) AS total_tasks,
                  (SELECT COUNT(*) FROM learning_plan_task t WHERE t.plan_id = p.id AND t.status = 'COMPLETED') AS done_tasks
                FROM learning_plan p
                WHERE p.student_id = ? AND p.course_id = ?
                  AND p.status IN ('SCHEDULED', 'ACTIVE') AND p.end_date >= ?
                ORDER BY p.confirmed_at DESC, p.id DESC
                LIMIT 1
                """, (rs, n) -> new PlanData.ActivePlanBrief(
                rs.getString("id"), rs.getString("title"),
                rs.getDate("start_date").toLocalDate(), rs.getDate("end_date").toLocalDate(),
                rs.getString("status"), rs.getInt("total_tasks"), rs.getInt("done_tasks")
        ), studentId, courseId, Date.valueOf(today));
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 校验课程为 PUBLISHED 状态；已下架返回 409 COURSE_UNAVAILABLE，草稿或不存在返回 404。 */
    private void requirePublishedCourse(long courseId) {
        String status = loadCourseStatus(courseId);
        if (status == null || "DRAFT".equals(status)) throw PlanError.notFound();
        if (!"PUBLISHED".equals(status)) {
            throw new PlanError(HttpStatus.CONFLICT, "COURSE_UNAVAILABLE", "该课程当前不可访问",
                    "课程已下架，无法新建计划或修改任务进度；已保存的历史计划可只读回看。");
        }
    }

    /** 查询课程状态。 */
    private String loadCourseStatus(long courseId) {
        var rows = db.queryForList("SELECT status FROM course WHERE id = ?", String.class, courseId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 校验必须提供非空幂等键。 */
    private static void requireIdempotencyKey(String key) {
        if (key == null || key.isBlank() || key.length() > 128) throw PlanError.missingIdempotencyKey();
    }

    /** 查询既有幂等回执，同键不同内容抛出 409。 */
    private String findReceipt(long actorId, String scope, String op, String key, String digest) {
        List<String[]> rows = db.query("""
                SELECT request_digest, CAST(response_json AS CHAR)
                FROM operation_request
                WHERE actor_id = ? AND scope_key = ? AND operation_type = ? AND request_key = ?
                """, (rs, n) -> new String[]{rs.getString(1), rs.getString(2)}, actorId, scope, op, key);
        if (rows.isEmpty()) return null;
        if (!Objects.equals(rows.get(0)[0], digest)) throw PlanError.idempotencyConflict();
        return rows.get(0)[1];
    }

    /** 持久化操作幂等回执。 */
    private void saveReceipt(long actorId, String scope, String op, String key, String digest, String resId, String body) {
        db.update("""
                INSERT INTO operation_request(actor_id, scope_key, operation_type, request_key, request_digest,
                  status, result_resource_id, response_json)
                VALUES (?, ?, ?, ?, ?, 'SUCCEEDED', ?, ?)
                """, actorId, scope, op, key, digest, resId, body);
    }

    /** 写入学习计划关键操作审计事件。 */
    private void audit(long actorId, long courseId, String action, String targetType, String targetId, String traceId) {
        db.update("""
                INSERT INTO audit_event(actor_id, course_id, action, target_type, target_id, result_status, trace_id)
                VALUES (?, ?, ?, ?, ?, 'SUCCEEDED', ?)
                """, actorId, courseId, action, targetType, targetId, traceId);
    }

    /** 执行返回自增主键的插入 SQL。 */
    private long insertId(String sql, Object... args) {
        var keys = new GeneratedKeyHolder();
        db.update(conn -> {
            var ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
            return ps;
        }, keys);
        return Objects.requireNonNull(keys.getKey()).longValue();
    }

    /** 计算请求载荷 SHA-256 摘要。 */
    private String digestJson(Object obj) {
        try {
            byte[] bytes = json.writeValueAsString(obj).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** 沿异常因果链判断本次下游调用失败是否由读取或请求超时引起（最多回溯 10 层）。 */
    private static boolean isTimeout(Throwable ex) {
        Throwable cur = ex;
        for (int depth = 0; cur != null && depth < 10; depth++, cur = cur.getCause()) {
            if (cur instanceof SocketTimeoutException || cur instanceof HttpTimeoutException) {
                return true;
            }
        }
        return false;
    }

    /** 映射数据库学习计划行。 */
    private record DbPlanRow(long id, long courseId, String title, LocalDate startDate, LocalDate endDate, String status, Instant confirmedAt) {}
}

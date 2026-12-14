package com.example.backend.module.chat;

import com.example.backend.common.web.AiTrafficGuard;
import com.example.backend.common.web.RequestIdFilter;
import com.example.backend.config.AppProperties;
import com.example.backend.module.rag.ExecutionRegistry;
import com.example.backend.module.rag.RagData;
import com.example.backend.module.rag.RagEvidenceService;
import com.example.backend.module.document.DocumentFiles;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.context.request.async.CallableProcessingInterceptor;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** 管理课程会话隔离、单轮并发锁、滚动摘要持久化、引用权限动态校验及 FastAPI Agent 同步编排调用。 */
@Service
public class ChatService {
    private static final Logger log = LoggerFactory.getLogger(ChatService.class);
    private static final int MAX_PAGE_SIZE = 50;
    private static final int RECENT_HISTORY_LIMIT = 12;
    private static final long TURN_LOCK_SECONDS = 90L;
    private static final Set<String> CHAT_TOOLS = Set.of(
            "retrieval_scope", "retrieval_chunks", "evidence_resolution", "evidence_images",
            "course_outline", "learning_statistics", "wrong_question_summaries", "conversation_messages"
    );

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final RagEvidenceService evidence;
    private final ExecutionRegistry registry;
    private final RestClient aiClient;
    private final HttpClient streamHttpClient;
    private final AiTrafficGuard aiGuard;
    private final AppProperties properties;
    private final ObjectMapper json;
    private final Path storageRoot;
    private final DocumentFiles documentFiles;
    private final ScheduledExecutorService streamWatchdog;

    /** 注入数据库、编程式短事务模板、检索范围与执行凭据注册表、AI 流量防护器及在线 AI 客户端。 */
    public ChatService(
            JdbcTemplate db,
            PlatformTransactionManager txManager,
            RagEvidenceService evidence,
            ExecutionRegistry registry,
            @Qualifier("aiExecutionRestClient") RestClient aiClient,
            AiTrafficGuard aiGuard,
            DocumentFiles documentFiles,
            AppProperties properties,
            ObjectMapper json
    ) {
        this.db = db;
        this.documentFiles = documentFiles;
        this.tx = new TransactionTemplate(txManager);
        this.evidence = evidence;
        this.registry = registry;
        this.aiClient = aiClient;
        this.aiGuard = aiGuard;
        this.streamHttpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        this.properties = properties;
        this.json = json;
        this.storageRoot = Path.of(properties.getStorage().getDataRoot()).toAbsolutePath().normalize();
        this.streamWatchdog = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "chat-stream-watchdog");
            t.setDaemon(true);
            return t;
        });
    }

    /** 应用关闭时立即中止流式读取超时看门狗线程。 */
    @PreDestroy
    void shutdownWatchdog() {
        streamWatchdog.shutdownNow();
    }

    /** 按学生与课程分页查询本人会话列表（已下架课程保留既有会话并标注只读，草稿课程统一返回 404）。 */
    public ChatData.Page<ChatData.ConversationView> listConversations(long studentId, long courseId, int page, int pageSize) {
        String courseStatus = loadCourseStatus(courseId);
        if (courseStatus == null || "DRAFT".equals(courseStatus)) throw ChatError.notFound();
        boolean readOnly = !"PUBLISHED".equals(courseStatus);
        int safePage = Math.max(1, page);
        int safeSize = Math.max(1, Math.min(pageSize, MAX_PAGE_SIZE));

        Long total = db.queryForObject(
                "SELECT COUNT(*) FROM chat_conversation WHERE student_id = ? AND course_id = ?",
                Long.class, studentId, courseId);
        long totalCount = total == null ? 0L : total;
        if (totalCount == 0L) {
            return new ChatData.Page<>(List.of(), safePage, safeSize, 0L);
        }
        Instant now = Instant.now();
        List<ChatData.ConversationView> items = db.query("""
                SELECT id, course_id, title, last_activity_at, active_turn_id, active_turn_expires_at
                FROM chat_conversation
                WHERE student_id = ? AND course_id = ?
                ORDER BY last_activity_at DESC, id DESC
                LIMIT ? OFFSET ?
                """, (rs, n) -> {
            String activeTurn = rs.getString("active_turn_id");
            Timestamp expTs = rs.getTimestamp("active_turn_expires_at");
            boolean busy = activeTurn != null && expTs != null && expTs.toInstant().isAfter(now);
            return new ChatData.ConversationView(
                    rs.getString("id"),
                    rs.getString("course_id"),
                    rs.getString("title"),
                    rs.getTimestamp("last_activity_at").toInstant(),
                    readOnly,
                    busy
            );
        }, studentId, courseId, safeSize, (safePage - 1L) * safeSize);
        return new ChatData.Page<>(items, safePage, safeSize, totalCount);
    }

    /** 在已发布课程中为当前学生新建独立会话（支持幂等键防重）。 */
    @Transactional
    public ChatData.ConversationView createConversation(
            long studentId, long courseId, ChatData.CreateConversationRequest req, String idempotencyKey
    ) {
        requireIdempotencyKey(idempotencyKey);
        String scope = "course:" + courseId + ":conv-create";
        String digest = digestJson(req == null ? Map.of() : req);
        String cached = findReceipt(studentId, scope, "CONVERSATION_CREATE", idempotencyKey, digest);
        if (cached != null) return json.readValue(cached, ChatData.ConversationView.class);

        requirePublishedCourse(courseId);
        String title = (req == null || req.title() == null || req.title().isBlank()) ? "新课程对话" : req.title().strip();
        Instant now = Instant.now();
        long convId = insertId("""
                INSERT INTO chat_conversation(student_id, course_id, title, last_activity_at)
                VALUES (?, ?, ?, ?)
                """, studentId, courseId, title, Timestamp.from(now));
        var view = new ChatData.ConversationView(Long.toString(convId), Long.toString(courseId), title, now, false, false);
        saveReceipt(studentId, scope, "CONVERSATION_CREATE", idempotencyKey, digest, Long.toString(convId), json.writeValueAsString(view));
        return view;
    }

    /** 按 seqNo 游标读取本人同课程会话历史消息（返回按 seqNo 升序排列，含动态鉴权后的引用卡片）。 */
    public ChatData.MessagesPage listMessages(
            long studentId, long courseId, long conversationId, Integer beforeSeq, int limit
    ) {
        String courseStatus = loadCourseStatus(courseId);
        if (courseStatus == null) throw ChatError.notFound();
        if (!conversationExists(studentId, courseId, conversationId)) throw ChatError.notFound();
        boolean readOnly = !"PUBLISHED".equals(courseStatus);
        int safeLimit = Math.max(1, Math.min(limit, MAX_PAGE_SIZE));

        List<DbMessageRow> descRows = db.query("""
                SELECT id, seq_no, speaker, message_type, content, CAST(metadata_json AS CHAR) AS metadata_json, created_at
                FROM chat_message
                WHERE student_id = ? AND course_id = ? AND conversation_id = ?
                  AND (? IS NULL OR seq_no < ?)
                ORDER BY seq_no DESC
                LIMIT ?
                """, (rs, n) -> new DbMessageRow(
                rs.getLong("id"), rs.getInt("seq_no"), rs.getString("speaker"),
                rs.getString("message_type"), rs.getString("content"),
                rs.getString("metadata_json"), rs.getTimestamp("created_at").toInstant()
        ), studentId, courseId, conversationId, beforeSeq, beforeSeq, safeLimit + 1);

        boolean hasMore = descRows.size() > safeLimit;
        if (hasMore) {
            descRows = new ArrayList<>(descRows.subList(0, safeLimit));
        }
        Collections.reverse(descRows);
        Integer nextBefore = hasMore && !descRows.isEmpty() ? descRows.get(0).seqNo() : null;

        Map<Long, String> replyContents = new HashMap<>();
        for (DbMessageRow row : descRows) {
            if ("ASSISTANT".equals(row.speaker())) {
                replyContents.put(row.id(), row.content());
            }
        }
        Map<Long, List<ChatData.CitationView>> citationsMap = loadCitationsForMessages(
                studentId, courseId, conversationId, descRows.stream().map(DbMessageRow::id).toList(),
                replyContents, !readOnly);
        List<ChatData.MessageView> views = descRows.stream()
                .map(row -> toMessageView(row, citationsMap.getOrDefault(row.id(), List.of())))
                .toList();
        return new ChatData.MessagesPage(views, nextBefore, readOnly);
    }

    /** 单选删除本人会话及其消息原文、摘要与引用，不影响已保存的正式答题、错题或计划。 */
    @Transactional
    public void deleteConversation(long studentId, long courseId, long conversationId, String traceId) {
        if (!conversationExists(studentId, courseId, conversationId)) throw ChatError.notFound();
        purgeConversation(studentId, courseId, conversationId);
        audit(studentId, courseId, "CONVERSATION_DELETE", "CHAT_CONVERSATION", Long.toString(conversationId), traceId);
    }

    /** 一次校验归属后批量删除本人同课程多个会话（支持幂等键，已删结果不恢复）。 */
    @Transactional
    public ChatData.BatchDeleteView batchDeleteConversations(
            long studentId, long courseId, ChatData.BatchDeleteRequest req, String idempotencyKey, String traceId
    ) {
        requireIdempotencyKey(idempotencyKey);
        String scope = "course:" + courseId + ":conv-delete-batch";
        String digest = digestJson(req);
        String cached = findReceipt(studentId, scope, "CONVERSATION_DELETE_BATCH", idempotencyKey, digest);
        if (cached != null) return json.readValue(cached, ChatData.BatchDeleteView.class);

        Set<Long> ids = new LinkedHashSet<>();
        for (String raw : req.conversationIds()) {
            if (raw == null || !raw.matches("^[1-9][0-9]{0,18}$")) {
                throw new ChatError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "会话标识格式无效。");
            }
            ids.add(Long.parseLong(raw));
        }
        String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
        List<Object> params = new ArrayList<>();
        params.add(studentId);
        params.add(courseId);
        params.addAll(ids);
        List<Long> owned = db.queryForList(
                "SELECT id FROM chat_conversation WHERE student_id = ? AND course_id = ? AND id IN (" + placeholders + ")",
                Long.class, params.toArray());
        if (owned.size() != ids.size()) {
            throw ChatError.notFound();
        }
        for (Long cid : owned) {
            purgeConversation(studentId, courseId, cid);
        }
        var view = new ChatData.BatchDeleteView(owned.size());
        saveReceipt(studentId, scope, "CONVERSATION_DELETE_BATCH", idempotencyKey, digest,
                Integer.toString(owned.size()), json.writeValueAsString(view));
        audit(studentId, courseId, "CONVERSATION_DELETE_BATCH", "COURSE", Long.toString(courseId), traceId);
        return view;
    }

    /** 校验提问内容、幂等键及可选章节过滤条件（同步和流式共用）。 */
    private ValidatedTurnInput validateTurnInput(long courseId, ChatData.TurnRequest req, String idempotencyKey) {
        requireIdempotencyKey(idempotencyKey);
        String cleanText = req.text().strip();
        if (cleanText.isEmpty()) {
            throw new ChatError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "请输入要咨询的问题。");
        }
        Long chapterId = parseOptionalId(req.chapterId());
        if (chapterId != null) {
            boolean chOk = !db.queryForList(
                    "SELECT id FROM chapter WHERE course_id = ? AND id = ? AND status = 'ACTIVE'",
                    Long.class, courseId, chapterId).isEmpty();
            if (!chOk) {
                throw new ChatError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_FILTER", "所选章节不属于当前课程或已停用。");
            }
        }
        if (req.pageFocus() != null) {
            Long versionId = parseOptionalId(req.pageFocus().versionId());
            if (versionId == null) {
                throw new ChatError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_FILTER", "页级检索锚点中的资料版本标识无效。");
            }
            Long docId = null;
            if (req.pageFocus().documentId() != null && !req.pageFocus().documentId().isBlank()) {
                docId = parseOptionalId(req.pageFocus().documentId());
                if (docId == null) {
                    throw new ChatError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_FILTER", "页级检索锚点中的资料标识无效。");
                }
            }
            List<Long> matchedDocIds = db.queryForList("""
                    SELECT v.document_id
                    FROM document_version v
                    JOIN course_document d ON d.id = v.document_id AND d.course_id = v.course_id
                    WHERE v.course_id = ?
                      AND v.id = ?
                      AND d.availability_status = 'ACTIVE'
                      AND d.current_version_id = v.id
                      AND v.review_status = 'APPROVED'
                      AND v.index_status = 'READY'
                      AND v.student_preview_allowed = 1
                    """, Long.class, courseId, versionId);
            if (matchedDocIds.isEmpty()) {
                throw new ChatError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_FILTER", "页级检索锚点对应的资料版本不存在、未发布或暂无预览权限。");
            }
            if (docId != null && !docId.equals(matchedDocIds.get(0))) {
                throw new ChatError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_FILTER", "页级检索锚点中的资料标识与当前版本不匹配。");
            }
        }
        return new ValidatedTurnInput(cleanText, chapterId);
    }

    /** 构造发送给 FastAPI Agent 的可信执行载荷（同步与流式共用）。 */
    private ChatData.AgentExecutionRequest buildAgentPayload(
            ExecutionRegistry.Record exec, long studentId, long conversationId, PreparedTurn prepared, ChatData.TurnRequest req, String cleanText
    ) {
        var execCtx = new RagData.ExecutionContext(
                exec.executionId(),
                exec.entry(),
                Long.toString(exec.courseId()),
                exec.actorRole(),
                exec.chapterId() == null ? null : Long.toString(exec.chapterId()),
                null,
                exec.deadlineAt(),
                List.copyOf(exec.allowedTools()),
                exec.scopeRevision()
        );
        ChatData.UserPreferences prefs = loadUserPreferences(studentId);
        return new ChatData.AgentExecutionRequest(
                execCtx,
                Long.toString(conversationId),
                Long.toString(prepared.userMessage().id()),
                new ChatData.AgentTurnInput(cleanText, req.chapterId(), req.practiceRef(), req.selectedOptionKey(), req.pageFocus(), prefs),
                prepared.history()
        );
    }

    /** 读取当前学生的非隐私个性化学习偏好，缺失时安全回退默认均衡配置。 */
    private ChatData.UserPreferences loadUserPreferences(long studentId) {
        List<ChatData.UserPreferences> rows = db.query(
                "SELECT learning_goal, ai_answer_style FROM app_user WHERE id = ?",
                (rs, n) -> new ChatData.UserPreferences(rs.getString(1), rs.getString(2)),
                studentId);
        return rows.isEmpty() ? new ChatData.UserPreferences("COURSE_STUDY", "BALANCED") : rows.get(0);
    }

    /** 执行同步课程 AI 问答轮次：短事务落提问与抢占锁 → 事务外调 FastAPI Agent → 短事务二次鉴权落回复、引用与滚动摘要。 */
    public ChatData.TurnView executeTurn(
            long studentId, long courseId, long conversationId,
            ChatData.TurnRequest req, String idempotencyKey, String traceId
    ) {
        var input = validateTurnInput(courseId, req, idempotencyKey);
        String cleanText = input.cleanText();
        Long chapterId = input.chapterId();

        String scope = "course:" + courseId + ":conv:" + conversationId + ":turn";
        String digest = digestJson(req);
        String cached = findReceipt(studentId, scope, "CHAT_TURN", idempotencyKey, digest);
        if (cached != null) {
            // 重复提交已完成的同键请求前，复核会话仍存在（防止已删除会话经幂等回执复活）
            if (!conversationExists(studentId, courseId, conversationId)) throw ChatError.notFound();
            return json.readValue(cached, ChatData.TurnView.class);
        }

        // 阶段 1 & 2：先申请用户配额与全局并发许可，再落提问、签发凭据并调用 FastAPI LangGraph Agent
        String turnId = "turn-" + UUID.randomUUID();
        PreparedTurn prepared;
        ChatData.AgentExecutionResult agentResult;
        try (var ignoredPermit = aiGuard.acquire(studentId)) {
            prepared = tx.execute(status -> prepareTurnTx(
                    studentId, courseId, conversationId, cleanText, req, turnId));
            Objects.requireNonNull(prepared);

            ExecutionRegistry.Record exec = null;
            try {
                var retrievalScope = evidence.retrievalScope(courseId, chapterId, null, true);
                exec = registry.issue(
                        "CHAT", studentId, "STUDENT", courseId, chapterId, null, conversationId,
                        CHAT_TOOLS, retrievalScope.scopeRevision(), (int) TURN_LOCK_SECONDS
                );
                var payload = buildAgentPayload(exec, studentId, conversationId, prepared, req, cleanText);
                agentResult = callAgent(payload, exec.token(), traceId, courseId);
            } catch (RuntimeException ex) {
                abortPreparedTurnQuietly(studentId, courseId, conversationId, turnId, prepared.userMessage().id());
                throw ex;
            } finally {
                if (exec != null) {
                    registry.revoke(exec.executionId());
                }
            }
        }

        // 阶段 3：短事务内二次核验会话/课程状态与执行权，复核引用，落回复、引用、滚动摘要与幂等回执
        try {
            return Objects.requireNonNull(tx.execute(status -> commitTurnTx(
                    studentId, courseId, conversationId, turnId, prepared, agentResult, scope, idempotencyKey, digest, traceId)));
        } catch (RuntimeException ex) {
            releaseTurnLockQuietly(studentId, courseId, conversationId, turnId);
            throw ex;
        }
    }

    /** 封装流式响应体及绑定到当前异步请求生命周期的幂等资源释放拦截器。 */
    public record PreparedStream(
            StreamingResponseBody body,
            CallableProcessingInterceptor lifecycleInterceptor,
            String interceptorKey
    ) {}

    /** 预校验流式问答轮次、幂等回执与配额并发许可，返回流式响应体与请求生命周期清理钩子。 */
    public PreparedStream prepareTurnStream(
            long studentId, long courseId, long conversationId,
            ChatData.TurnRequest req, String idempotencyKey, String traceId
    ) {
        var input = validateTurnInput(courseId, req, idempotencyKey);
        String cleanText = input.cleanText();
        Long chapterId = input.chapterId();

        String scope = "course:" + courseId + ":conv:" + conversationId + ":turn";
        String digest = digestJson(req);
        String cached = findReceipt(studentId, scope, "CHAT_TURN", idempotencyKey, digest);
        if (cached != null) {
            if (!conversationExists(studentId, courseId, conversationId)) throw ChatError.notFound();
            return new PreparedStream(
                    out -> writeSseFrame(out, "done", cached),
                    new CallableProcessingInterceptor() {},
                    "chat-stream-cached-" + UUID.randomUUID()
            );
        }

        // 前置阶段仍在 Servlet 线程同步执行，确保 404/409/422/429/503 直接以 problem+json 响应
        AiTrafficGuard.Permit permit = aiGuard.acquire(studentId);
        String turnId = "turn-" + UUID.randomUUID();
        PreparedTurn prepared = null;
        ExecutionRegistry.Record exec = null;
        ChatData.AgentExecutionRequest payload;
        try {
            prepared = tx.execute(status -> prepareTurnTx(
                    studentId, courseId, conversationId, cleanText, req, turnId));
            Objects.requireNonNull(prepared);
            var retrievalScope = evidence.retrievalScope(courseId, chapterId, null, true);
            exec = registry.issue(
                    "CHAT", studentId, "STUDENT", courseId, chapterId, null, conversationId,
                    CHAT_TOOLS, retrievalScope.scopeRevision(), (int) TURN_LOCK_SECONDS
            );
            payload = buildAgentPayload(exec, studentId, conversationId, prepared, req, cleanText);
        } catch (RuntimeException ex) {
            if (exec != null) {
                registry.revoke(exec.executionId());
            }
            if (prepared != null) {
                abortPreparedTurnQuietly(studentId, courseId, conversationId, turnId, prepared.userMessage().id());
            }
            permit.close();
            throw ex;
        }

        final PreparedTurn readyTurn = prepared;
        final ExecutionRegistry.Record issuedExec = exec;
        final ChatData.AgentExecutionRequest streamPayload = payload;
        final StreamTurnLease lease = new StreamTurnLease(
                studentId, courseId, conversationId, turnId, readyTurn.userMessage().id(), issuedExec.executionId(), permit
        );
        CallableProcessingInterceptor lifecycle = new CallableProcessingInterceptor() {
            @Override
            public <T> Object handleTimeout(NativeWebRequest request, Callable<T> task) {
                lease.abortUpstream();
                lease.releaseIfNeeded();
                return RESULT_NONE;
            }

            @Override
            public <T> Object handleError(NativeWebRequest request, Callable<T> task, Throwable t) {
                lease.abortUpstream();
                lease.releaseIfNeeded();
                return RESULT_NONE;
            }

            @Override
            public <T> void afterCompletion(NativeWebRequest request, Callable<T> task) {
                lease.abortUpstream();
                lease.releaseIfNeeded();
            }
        };

        StreamingResponseBody body = out -> {
            try {
                var userView = toMessageView(readyTurn.userMessage(), List.of());
                writeSseFrame(out, "accepted", json.writeValueAsString(Map.of("turnId", turnId, "userMessage", userView)));
                writeSseFrame(out, "status", json.writeValueAsString(Map.of("stage", "preparing", "label", "已收到问题，正在分析意图…")));

                ChatData.AgentExecutionResult agentResult = callAgentStream(streamPayload, issuedExec.token(), traceId, courseId, out, lease);
                ChatData.TurnView turnView = Objects.requireNonNull(tx.execute(status -> commitTurnTx(
                        studentId, courseId, conversationId, turnId, readyTurn, agentResult, scope, idempotencyKey, digest, traceId)));
                lease.markCommitted();
                writeSseFrame(out, "done", json.writeValueAsString(turnView));
            } catch (ChatError ex) {
                lease.releaseIfNeeded();
                writeSseErrorQuietly(out, ex.code, ex.getMessage());
            } catch (RuntimeException | IOException ex) {
                lease.releaseIfNeeded();
                log.warn("Stream turn failed requestId={} courseId={} error={}", traceId, courseId, ex.getClass().getSimpleName());
                writeSseErrorQuietly(out, "AI_BAD_RESPONSE", "AI 流式回答中断，请稍后重试。");
            } finally {
                lease.releaseIfNeeded();
            }
        };
        return new PreparedStream(body, lifecycle, "chat-stream-" + turnId);
    }

    /** 校验本人会话归属、课程发布状态、资料版本与学生预览授权后返回引用对应的网页预览文件（优先读取 Office 转码 PDF）。 */
    public MediaFile previewCitationPdf(long studentId, long courseId, long conversationId, long citationId) {
        requirePublishedCourse(courseId);
        if (!conversationExists(studentId, courseId, conversationId)) throw ChatError.notFound();
        List<DbPreviewFile> rows = db.query("""
                SELECT COALESCE(v.preview_file_key, v.original_file_key) AS preview_key,
                  v.student_preview_allowed, v.review_status, v.index_status,
                  d.availability_status, d.current_version_id, v.id AS vid
                FROM chat_message_citation c
                JOIN document_version v ON v.course_id = c.course_id AND v.id = c.document_version_id
                JOIN course_document d ON d.course_id = v.course_id AND d.id = v.document_id
                WHERE c.student_id = ? AND c.course_id = ? AND c.conversation_id = ? AND c.id = ?
                """, (rs, n) -> new DbPreviewFile(
                rs.getString("preview_key"),
                rs.getBoolean("student_preview_allowed"),
                "ACTIVE".equals(rs.getString("availability_status"))
                        && Objects.equals(rs.getObject("current_version_id", Long.class), rs.getLong("vid"))
                        && "APPROVED".equals(rs.getString("review_status"))
                        && "READY".equals(rs.getString("index_status"))
        ), studentId, courseId, conversationId, citationId);
        if (rows.isEmpty()) throw ChatError.notFound();
        var row = rows.get(0);
        if (!row.validPublished() || !row.studentPreviewAllowed()) {
            throw new ChatError(HttpStatus.FORBIDDEN, "PREVIEW_NOT_ALLOWED", "该引用资料当前已更新、下架或未授权预览。");
        }
        String key = row.fileKey();
        if (key == null || !key.matches("(raw/[a-f0-9-]{36}\\.(pdf|md|txt|png|jpg|webp)|parsed/preview/[a-f0-9-]{36}\\.pdf)")) {
            throw ChatError.notFound();
        }
        Path file = storageRoot.resolve(key);
        if (!Files.isRegularFile(file)) throw ChatError.notFound();
        return new MediaFile(new FileSystemResource(file), DocumentFiles.mediaTypeForKey(key));
    }

    /** 校验课程已发布且资料图示所属版本当前有效并允许学生预览后，返回受控示意图裁片。 */
    public MediaFile previewDocumentAsset(long courseId, long assetId) {
        requirePublishedCourse(courseId);
        List<DbPreviewFile> rows = db.query("""
                SELECT a.file_key, v.student_preview_allowed,
                  (d.availability_status = 'ACTIVE' AND d.current_version_id = v.id
                    AND v.review_status = 'APPROVED' AND v.index_status = 'READY') AS valid_pub
                FROM document_asset a
                JOIN document_version v ON v.course_id = a.course_id AND v.id = a.document_version_id
                JOIN course_document d ON d.course_id = v.course_id AND d.id = v.document_id
                WHERE a.course_id = ? AND a.id = ?
                """, (rs, n) -> new DbPreviewFile(
                rs.getString("file_key"), rs.getBoolean("student_preview_allowed"), rs.getBoolean("valid_pub")
        ), courseId, assetId);
        if (rows.isEmpty()) throw ChatError.notFound();
        var row = rows.get(0);
        if (!row.validPublished() || !row.studentPreviewAllowed()) {
            throw new ChatError(HttpStatus.FORBIDDEN, "PREVIEW_NOT_ALLOWED", "该示意图所属资料当前不可预览。");
        }
        String key = row.fileKey();
        if (key == null || !key.matches("parsed/assets/[a-f0-9-]{36}\\.(png|jpg|webp)")) throw ChatError.notFound();
        Path file = storageRoot.resolve(key);
        if (!Files.isRegularFile(file)) throw ChatError.notFound();
        MediaType type = key.endsWith(".jpg") ? MediaType.IMAGE_JPEG
                : key.endsWith(".webp") ? MediaType.parseMediaType("image/webp") : MediaType.IMAGE_PNG;
        return new MediaFile(new FileSystemResource(file), type);
    }

    /** 供 FastAPI 在线工具按 messageId 回查本人同课程同会话的原消息及即时题结构，跨会话一律返回 404。 */
    public ChatData.InternalMessageView loadMessageForAgent(long studentId, long courseId, long conversationId, long messageId) {
        List<DbMessageRow> rows = db.query("""
                SELECT id, seq_no, speaker, message_type, content, CAST(metadata_json AS CHAR) AS metadata_json, created_at
                FROM chat_message
                WHERE student_id = ? AND course_id = ? AND conversation_id = ? AND id = ?
                """, (rs, n) -> new DbMessageRow(
                rs.getLong("id"), rs.getInt("seq_no"), rs.getString("speaker"),
                rs.getString("message_type"), rs.getString("content"),
                rs.getString("metadata_json"), rs.getTimestamp("created_at").toInstant()
        ), studentId, courseId, conversationId, messageId);
        if (rows.isEmpty()) throw ChatError.notFound();
        DbMessageRow row = rows.get(0);
        ParsedMeta meta = parseMeta(row.metadataJson());
        return new ChatData.InternalMessageView(
                Long.toString(row.id()), row.seqNo(), row.speaker(), row.content(), meta.practiceQuestions());
    }

    /** 短事务 1：锁定会话、校验单轮并发锁、插入学生提问并构造同会话历史上下文。 */
    private PreparedTurn prepareTurnTx(
            long studentId, long courseId, long conversationId,
            String cleanText, ChatData.TurnRequest req, String turnId
    ) {
        requirePublishedCourse(courseId);
        List<DbConvLock> convs = db.query("""
                SELECT id, title, active_turn_id, active_turn_expires_at
                FROM chat_conversation
                WHERE student_id = ? AND course_id = ? AND id = ?
                FOR UPDATE
                """, (rs, n) -> new DbConvLock(
                rs.getLong("id"), rs.getString("title"), rs.getString("active_turn_id"),
                rs.getTimestamp("active_turn_expires_at") == null ? null : rs.getTimestamp("active_turn_expires_at").toInstant()
        ), studentId, courseId, conversationId);
        if (convs.isEmpty()) throw ChatError.notFound();

        DbConvLock conv = convs.get(0);
        Instant now = Instant.now();
        if (conv.activeTurnId() != null && conv.activeTurnExpiresAt() != null && conv.activeTurnExpiresAt().isAfter(now)) {
            throw new ChatError(HttpStatus.CONFLICT, "CONVERSATION_BUSY", "当前会话正在生成回复",
                    "请等待上一条问题回复完成后再发送新消息。");
        }

        // 若附带 practiceRef，先校验目标消息属于本人当前会话，阻止跨会话引用
        if (req.practiceRef() != null) {
            Long refMsgId = parseOptionalId(req.practiceRef().messageId());
            if (refMsgId == null || db.queryForList("""
                    SELECT id FROM chat_message
                    WHERE student_id = ? AND course_id = ? AND conversation_id = ? AND id = ?
                    """, Long.class, studentId, courseId, conversationId, refMsgId).isEmpty()) {
                throw new ChatError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_PRACTICE_REF", "所引用的题目不属于当前会话。");
            }
        }

        // 读取既有摘要及摘要边界之后的近期完整消息
        List<DbSummary> summaries = db.query("""
                SELECT through_seq_no, summary_text
                FROM chat_summary
                WHERE student_id = ? AND course_id = ? AND conversation_id = ?
                """, (rs, n) -> new DbSummary(rs.getInt("through_seq_no"), rs.getString("summary_text")),
                studentId, courseId, conversationId);
        Integer throughSeq = summaries.isEmpty() ? null : summaries.get(0).throughSeqNo();
        String summaryText = summaries.isEmpty() ? null : summaries.get(0).summaryText();

        List<DbMessageRow> recentDesc = db.query("""
                SELECT id, seq_no, speaker, message_type, content, CAST(metadata_json AS CHAR) AS metadata_json, created_at
                FROM chat_message
                WHERE student_id = ? AND course_id = ? AND conversation_id = ?
                  AND (? IS NULL OR seq_no > ?)
                ORDER BY seq_no DESC
                LIMIT ?
                """, (rs, n) -> new DbMessageRow(
                rs.getLong("id"), rs.getInt("seq_no"), rs.getString("speaker"),
                rs.getString("message_type"), rs.getString("content"),
                rs.getString("metadata_json"), rs.getTimestamp("created_at").toInstant()
        ), studentId, courseId, conversationId, throughSeq, throughSeq, RECENT_HISTORY_LIMIT);
        Collections.reverse(recentDesc);
        List<ChatData.HistoryMessage> historyMessages = recentDesc.stream()
                .map(r -> new ChatData.HistoryMessage(
                        Long.toString(r.id()), r.seqNo(), r.speaker(), r.content(), parseMeta(r.metadataJson()).practiceQuestions()))
                .toList();

        Integer maxSeq = db.queryForObject("""
                SELECT COALESCE(MAX(seq_no), 0) FROM chat_message
                WHERE student_id = ? AND course_id = ? AND conversation_id = ?
                """, Integer.class, studentId, courseId, conversationId);
        int nextSeq = (maxSeq == null ? 0 : maxSeq) + 1;

        String userMeta = null;
        if (req.practiceRef() != null || (req.selectedOptionKey() != null && !req.selectedOptionKey().isBlank())) {
            Map<String, Object> m = new LinkedHashMap<>();
            if (req.practiceRef() != null) m.put("practiceRef", req.practiceRef());
            if (req.selectedOptionKey() != null && !req.selectedOptionKey().isBlank()) m.put("selectedOptionKey", req.selectedOptionKey());
            userMeta = json.writeValueAsString(m);
        }
        long userMsgId = insertId("""
                INSERT INTO chat_message(student_id, course_id, conversation_id, seq_no, speaker, message_type, content, metadata_json, created_at)
                VALUES (?, ?, ?, ?, 'STUDENT', 'TEXT', ?, ?, ?)
                """, studentId, courseId, conversationId, nextSeq, cleanText, userMeta, Timestamp.from(now));

        // 首次发问时自动用首条问题精简更新默认标题
        String updatedTitle = "新课程对话".equals(conv.title()) && nextSeq == 1
                ? (cleanText.length() <= 24 ? cleanText : cleanText.substring(0, 24) + "…")
                : conv.title();
        db.update("""
                UPDATE chat_conversation
                SET title = ?, active_turn_id = ?, active_turn_expires_at = ?, last_activity_at = ?
                WHERE student_id = ? AND course_id = ? AND id = ?
                """, updatedTitle, turnId, Timestamp.from(now.plusSeconds(TURN_LOCK_SECONDS)), Timestamp.from(now),
                studentId, courseId, conversationId);

        DbMessageRow userRow = new DbMessageRow(userMsgId, nextSeq, "STUDENT", "TEXT", cleanText, userMeta, now);
        return new PreparedTurn(userRow, new ChatData.ConversationHistory(summaryText, throughSeq, historyMessages));
    }

    /** 短事务 2：二次校验会话存在、课程仍发布且仍持有当前轮次执行权，落盘 AI 回复、引用与滚动摘要。 */
    private ChatData.TurnView commitTurnTx(
            long studentId, long courseId, long conversationId, String turnId,
            PreparedTurn prepared, ChatData.AgentExecutionResult result,
            String scope, String idempotencyKey, String digest, String traceId
    ) {
        if (!"PUBLISHED".equals(loadCourseStatus(courseId))) {
            throw new ChatError(HttpStatus.CONFLICT, "COURSE_UNAVAILABLE", "课程已下架",
                    "生成回复期间该课程已被下架，本次回复未写入；您可只读查看已保存记录。");
        }
        List<String> activeTurns = db.queryForList("""
                SELECT active_turn_id FROM chat_conversation
                WHERE student_id = ? AND course_id = ? AND id = ?
                FOR UPDATE
                """, String.class, studentId, courseId, conversationId);
        if (activeTurns.isEmpty()) {
            throw new ChatError(HttpStatus.CONFLICT, "CONVERSATION_DELETED", "会话已删除", "生成期间该会话已被删除，结果已丢弃。");
        }
        if (!turnId.equals(activeTurns.get(0))) {
            throw new ChatError(HttpStatus.CONFLICT, "TURN_EXPIRED", "本轮生成已超时失效", "该轮执行权已释放，过期结果未写回。");
        }

        // 复核 Agent 回传的证据引用：仅保留仍归属当前课程且已发布启用的真实切片
        List<ChatData.AgentEvidenceRef> validRefs = filterValidCitations(courseId, result.evidenceRefs());
        List<ChatData.PracticeQuestionView> practiceQuestions = result.practiceQuestions() == null
                ? List.of() : result.practiceQuestions();
        String msgType = practiceQuestions.isEmpty() ? "TEXT" : "PRACTICE";
        String outcome = result.outcome() == null || result.outcome().isBlank() ? "ANSWERED" : result.outcome();
        String intent = result.intent() == null || result.intent().isBlank() ? "course_qa" : result.intent();

        Map<String, Object> metaObj = new LinkedHashMap<>();
        metaObj.put("outcome", outcome);
        metaObj.put("intent", intent);
        if (!practiceQuestions.isEmpty()) metaObj.put("practiceQuestions", practiceQuestions);
        if (result.dataBasis() != null) metaObj.put("dataBasis", result.dataBasis());
        String metaJson = json.writeValueAsString(metaObj);

        Integer maxSeq = db.queryForObject("""
                SELECT COALESCE(MAX(seq_no), 0) FROM chat_message
                WHERE student_id = ? AND course_id = ? AND conversation_id = ?
                """, Integer.class, studentId, courseId, conversationId);
        int replySeq = (maxSeq == null ? 0 : maxSeq) + 1;
        Instant now = Instant.now();
        String answerText = result.answer() == null || result.answer().isBlank()
                ? "当前未能生成有效回答，请稍后重试。" : result.answer().strip();

        long replyMsgId = insertId("""
                INSERT INTO chat_message(student_id, course_id, conversation_id, seq_no, speaker, message_type, content, metadata_json, created_at)
                VALUES (?, ?, ?, ?, 'ASSISTANT', ?, ?, ?, ?)
                """, studentId, courseId, conversationId, replySeq, msgType, answerText, metaJson, Timestamp.from(now));

        int order = 1;
        for (var ref : validRefs) {
            db.update("""
                    INSERT INTO chat_message_citation(student_id, course_id, conversation_id, reply_message_id,
                      document_version_id, chunk_id, citation_order)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """, studentId, courseId, conversationId, replyMsgId,
                    Long.parseLong(ref.documentVersionId()), Long.parseLong(ref.chunkId()), order++);
        }

        // 若 FastAPI 返回了合法的滚动摘要更新候选，按旧边界向前原子推进 chat_summary
        applySummaryCandidateIfValid(studentId, courseId, conversationId, result.summaryCandidate(), replySeq);

        db.update("""
                UPDATE chat_conversation
                SET active_turn_id = NULL, active_turn_expires_at = NULL, last_activity_at = ?
                WHERE student_id = ? AND course_id = ? AND id = ?
                """, Timestamp.from(now), studentId, courseId, conversationId);

        List<ChatData.CitationView> savedCitations = loadCitationsForMessages(
                studentId, courseId, conversationId, List.of(replyMsgId),
                Map.of(replyMsgId, answerText), true).getOrDefault(replyMsgId, List.of());
        var userView = toMessageView(prepared.userMessage(), List.of());
        var assistantRow = new DbMessageRow(replyMsgId, replySeq, "ASSISTANT", msgType, answerText, metaJson, now);
        var assistantView = toMessageView(assistantRow, savedCitations);
        var turnView = new ChatData.TurnView(turnId, userView, assistantView, outcome, intent);

        saveReceipt(studentId, scope, "CHAT_TURN", idempotencyKey, digest, Long.toString(replyMsgId), json.writeValueAsString(turnView));
        audit(studentId, courseId, "CHAT_TURN", "CHAT_CONVERSATION", Long.toString(conversationId), traceId);
        return turnView;
    }

    /** 向 FastAPI /internal/v1/agent/executions 发起同步执行并映射传输或下游错误。 */
    private ChatData.AgentExecutionResult callAgent(
            ChatData.AgentExecutionRequest payload, String execToken, String traceId, long courseId
    ) {
        long t0 = System.currentTimeMillis();
        try {
            String raw = aiClient.post()
                    .uri("/internal/v1/agent/executions")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + properties.getAi().getOutboundToken())
                    .header(ExecutionRegistry.TOKEN_HEADER, execToken)
                    .header(RequestIdFilter.HEADER_NAME, traceId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve()
                    .body(String.class);
            if (raw == null || raw.isBlank()) {
                throw new ChatError(HttpStatus.BAD_GATEWAY, "AI_BAD_RESPONSE", "AI 服务返回空响应，请稍后重试。");
            }
            JsonNode root = json.readTree(raw);
            JsonNode data = root.has("data") ? root.get("data") : root;
            ChatData.AgentExecutionResult res = json.treeToValue(data, ChatData.AgentExecutionResult.class);
            log.info("Agent turn finished requestId={} courseId={} intent={} outcome={} elapsedMs={}",
                    traceId, courseId, res.intent(), res.outcome(), System.currentTimeMillis() - t0);
            return res;
        } catch (ResourceAccessException ex) {
            boolean timeout = isTimeout(ex);
            log.warn("Agent call transport failure requestId={} courseId={} timeout={}", traceId, courseId, timeout);
            throw new ChatError(
                    timeout ? HttpStatus.GATEWAY_TIMEOUT : HttpStatus.SERVICE_UNAVAILABLE,
                    timeout ? "AI_TIMEOUT" : "DEPENDENCY_UNAVAILABLE",
                    timeout ? "AI 回答超时，请稍后核对会话记录或重试。" : "AI 服务暂不可用，请确认 AI 服务已启动。"
            );
        } catch (RestClientException ex) {
            if (isTimeout(ex)) {
                log.warn("Agent call read timeout requestId={} courseId={}", traceId, courseId);
                throw new ChatError(HttpStatus.GATEWAY_TIMEOUT, "AI_TIMEOUT", "AI 回答超时，请稍后核对会话记录或重试。");
            }
            log.warn("Agent call downstream error requestId={} courseId={} error={}", traceId, courseId, ex.getClass().getSimpleName());
            throw new ChatError(HttpStatus.BAD_GATEWAY, "AI_BAD_RESPONSE", "AI 答疑服务调用失败，请稍后重试。");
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

    /** 写入单帧 SSE 事件并立刻刷新至客户端连接。 */
    private static void writeSseFrame(OutputStream out, String eventName, String jsonData) throws IOException {
        StringBuilder frame = new StringBuilder();
        frame.append("event: ").append(eventName).append('\n');
        for (String line : jsonData.split("\\r?\\n", -1)) {
            frame.append("data: ").append(line).append('\n');
        }
        frame.append('\n');
        out.write(frame.toString().getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    /** 在流式阶段出错时向已建立的 SSE 输出流补发受控错误事件。 */
    private void writeSseErrorQuietly(OutputStream out, String code, String detail) {
        try {
            String msg = (detail == null || detail.isBlank()) ? "AI 答疑服务调用失败，请稍后重试。" : detail;
            writeSseFrame(out, "error", json.writeValueAsString(Map.of("code", code, "detail", msg)));
        } catch (IOException ignored) {
            // 客户端已主动断开连接时忽略写出异常
        }
    }

    /** 调用 FastAPI /internal/v1/agent/executions/stream 并将阶段/增量事件实时转发至客户端，同时施加响应头与正文的空闲/总时长读取上限。 */
    private ChatData.AgentExecutionResult callAgentStream(
            ChatData.AgentExecutionRequest payload, String execToken, String traceId, long courseId,
            OutputStream out, StreamTurnLease lease
    ) throws IOException {
        long t0 = System.currentTimeMillis();
        int idleTimeoutMs = Math.max(100, properties.getAi().getStreamIdleTimeoutMs());
        int totalTimeoutMs = Math.max(idleTimeoutMs, properties.getAi().getStreamTotalTimeoutMs());
        String baseUrl = properties.getAi().getBaseUrl().strip().replaceAll("/+$", "");
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/internal/v1/agent/executions/stream"))
                .timeout(Duration.ofMillis(Math.min(idleTimeoutMs, totalTimeoutMs)))
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + properties.getAi().getOutboundToken())
                .header(ExecutionRegistry.TOKEN_HEADER, execToken)
                .header(RequestIdFilter.HEADER_NAME, traceId)
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .header(HttpHeaders.ACCEPT, MediaType.TEXT_EVENT_STREAM_VALUE)
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload), StandardCharsets.UTF_8))
                .build();

        HttpResponse<InputStream> upstream;
        try {
            upstream = streamHttpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ChatError(HttpStatus.SERVICE_UNAVAILABLE, "DEPENDENCY_UNAVAILABLE", "AI 服务连接中断，请稍后重试。");
        } catch (IOException ex) {
            if (isTimeout(ex)) {
                throw new ChatError(HttpStatus.GATEWAY_TIMEOUT, "AI_TIMEOUT", "AI 回答超时，请稍后核对会话记录或重试。");
            }
            throw new ChatError(HttpStatus.SERVICE_UNAVAILABLE, "DEPENDENCY_UNAVAILABLE", "AI 服务暂不可用，请确认 AI 服务已启动。");
        }

        if (upstream.statusCode() >= 400) {
            try (InputStream body = upstream.body()) {
                body.readAllBytes();
            }
            if (upstream.statusCode() == 504) {
                throw new ChatError(HttpStatus.GATEWAY_TIMEOUT, "AI_TIMEOUT", "AI 回答超时，请稍后重试。");
            }
            throw new ChatError(HttpStatus.BAD_GATEWAY, "AI_BAD_RESPONSE", "AI 答疑服务调用失败，请稍后重试。");
        }

        ChatData.AgentExecutionResult result = null;
        InputStream rawBody = upstream.body();
        AtomicBoolean readTimedOut = new AtomicBoolean(false);
        AtomicReference<ScheduledFuture<?>> idleFutureRef = new AtomicReference<>();
        Runnable triggerReadTimeout = () -> {
            readTimedOut.set(true);
            closeQuietly(rawBody);
        };
        ScheduledFuture<?> totalFuture = streamWatchdog.schedule(triggerReadTimeout, totalTimeoutMs, TimeUnit.MILLISECONDS);
        Runnable rescheduleIdle = () -> {
            ScheduledFuture<?> next = streamWatchdog.schedule(triggerReadTimeout, idleTimeoutMs, TimeUnit.MILLISECONDS);
            ScheduledFuture<?> prev = idleFutureRef.getAndSet(next);
            if (prev != null) {
                prev.cancel(false);
            }
        };
        lease.bindUpstreamCloser(() -> closeQuietly(rawBody));
        rescheduleIdle.run();

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(rawBody, StandardCharsets.UTF_8))) {
            String eventName = null;
            StringBuilder dataBuf = new StringBuilder();
            while (true) {
                String line;
                try {
                    line = reader.readLine();
                } catch (IOException ex) {
                    if (readTimedOut.get() || isTimeout(ex)) {
                        log.warn("Agent stream read timeout requestId={} courseId={} idleMs={} totalMs={}",
                                traceId, courseId, idleTimeoutMs, totalTimeoutMs);
                        throw new ChatError(HttpStatus.GATEWAY_TIMEOUT, "AI_TIMEOUT", "AI 回答超时，请稍后核对会话记录或重试。");
                    }
                    throw ex;
                }
                if (line == null) {
                    break;
                }
                rescheduleIdle.run();
                if (line.isEmpty()) {
                    if (dataBuf.length() > 0) {
                        String rawData = dataBuf.toString();
                        String ev = (eventName == null || eventName.isBlank()) ? "message" : eventName;
                        if ("status".equals(ev) || "delta".equals(ev)) {
                            writeSseFrame(out, ev, rawData);
                        } else if ("result".equals(ev)) {
                            result = json.readValue(rawData, ChatData.AgentExecutionResult.class);
                        } else if ("error".equals(ev)) {
                            JsonNode errNode = json.readTree(rawData);
                            String detail = errNode.hasNonNull("detail") ? errNode.get("detail").asText() : "AI 答疑服务调用失败，请稍后重试。";
                            String code = errNode.hasNonNull("code") ? errNode.get("code").asText() : "AI_BAD_RESPONSE";
                            throw new ChatError(HttpStatus.BAD_GATEWAY, code, detail);
                        }
                    }
                    eventName = null;
                    dataBuf.setLength(0);
                    continue;
                }
                if (line.startsWith(":")) continue;
                if (line.startsWith("event:")) {
                    eventName = line.substring(6).strip();
                } else if (line.startsWith("data:")) {
                    if (dataBuf.length() > 0) dataBuf.append('\n');
                    dataBuf.append(line.substring(5).stripLeading());
                }
            }
        } finally {
            totalFuture.cancel(false);
            ScheduledFuture<?> idle = idleFutureRef.getAndSet(null);
            if (idle != null) {
                idle.cancel(false);
            }
            lease.bindUpstreamCloser(null);
        }
        if (result == null) {
            throw new ChatError(HttpStatus.BAD_GATEWAY, "AI_BAD_RESPONSE", "AI 流式服务未返回最终结果，请稍后重试。");
        }
        log.info("Agent stream turn finished requestId={} courseId={} intent={} outcome={} elapsedMs={}",
                traceId, courseId, result.intent(), result.outcome(), System.currentTimeMillis() - t0);
        return result;
    }

    /** 安静关闭底层流，供流式读取超时或请求中止时立即打断阻塞读取。 */
    private static void closeQuietly(InputStream stream) {
        if (stream == null) return;
        try {
            stream.close();
        } catch (IOException ignored) {
            // 关闭被中断的响应流时忽略底层异常
        }
    }

    /** 绑定单次 SSE 流式请求的幂等资源租约，确保无论任务被拒绝、取消、超时还是异常结束都能释放锁、凭据与并发名额。 */
    private final class StreamTurnLease {
        private final long studentId;
        private final long courseId;
        private final long conversationId;
        private final String turnId;
        private final long userMessageId;
        private final String executionId;
        private final AiTrafficGuard.Permit permit;
        private final AtomicBoolean committed = new AtomicBoolean(false);
        private final AtomicBoolean released = new AtomicBoolean(false);
        private final AtomicReference<Runnable> upstreamCloser = new AtomicReference<>();

        /** 初始化单轮流式问答持有的资源租约。 */
        private StreamTurnLease(
                long studentId,
                long courseId,
                long conversationId,
                String turnId,
                long userMessageId,
                String executionId,
                AiTrafficGuard.Permit permit
        ) {
            this.studentId = studentId;
            this.courseId = courseId;
            this.conversationId = conversationId;
            this.turnId = turnId;
            this.userMessageId = userMessageId;
            this.executionId = executionId;
            this.permit = permit;
        }

        /** 标记本轮回答已成功提交事务，后续释放阶段不再清理用户提问行。 */
        private void markCommitted() {
            committed.set(true);
        }

        /** 注册或清除当前正在读取的上游响应流关闭回调。 */
        private void bindUpstreamCloser(Runnable closer) {
            upstreamCloser.set(closer);
        }

        /** 主动关闭挂起中的上游响应流，唤醒正在阻塞读流的工作线程。 */
        private void abortUpstream() {
            Runnable closer = upstreamCloser.getAndSet(null);
            if (closer != null) {
                closer.run();
            }
        }

        /** 幂等清理未提交提问与会话锁，撤销执行凭据并归还 AI 并发名额。 */
        private void releaseIfNeeded() {
            if (!released.compareAndSet(false, true)) {
                return;
            }
            try {
                if (!committed.get()) {
                    abortPreparedTurnQuietly(studentId, courseId, conversationId, turnId, userMessageId);
                }
            } finally {
                registry.revoke(executionId);
                permit.close();
            }
        }
    }

    /** 校验 Agent 回传的证据引用均真实存在、同属目标课程且处于有效已发布状态（单条批量 SQL 消除 N+1）。 */
    private List<ChatData.AgentEvidenceRef> filterValidCitations(long courseId, List<ChatData.AgentEvidenceRef> refs) {
        if (refs == null || refs.isEmpty()) return List.of();
        List<ChatData.AgentEvidenceRef> candidates = new ArrayList<>();
        List<Long> chunkIds = new ArrayList<>();
        Set<String> seenChunks = new LinkedHashSet<>();
        for (var ref : refs) {
            if (ref == null || ref.chunkId() == null || ref.documentVersionId() == null) continue;
            if (!ref.chunkId().matches("^[1-9][0-9]{0,18}$") || !ref.documentVersionId().matches("^[1-9][0-9]{0,18}$")) continue;
            if (!seenChunks.add(ref.chunkId())) continue;
            candidates.add(ref);
            chunkIds.add(Long.parseLong(ref.chunkId()));
        }
        if (chunkIds.isEmpty()) return List.of();

        String placeholders = String.join(",", Collections.nCopies(chunkIds.size(), "?"));
        List<Object> params = new ArrayList<>();
        params.add(courseId);
        params.addAll(chunkIds);
        Map<String, String> validChunkVersions = new HashMap<>();
        db.query("""
                SELECT k.id, k.document_version_id
                FROM knowledge_chunk k
                JOIN document_version v ON v.id = k.document_version_id AND v.course_id = k.course_id
                JOIN course_document d ON d.id = v.document_id AND d.course_id = v.course_id AND d.current_version_id = v.id
                WHERE k.course_id = ? AND k.id IN (""" + placeholders + """
                )
                  AND d.availability_status = 'ACTIVE' AND v.review_status = 'APPROVED' AND v.index_status = 'READY'
                  AND k.is_enabled = 1 AND k.review_status = 'APPROVED'
                """, rs -> {
            validChunkVersions.put(rs.getString("id"), rs.getString("document_version_id"));
        }, params.toArray());

        List<ChatData.AgentEvidenceRef> out = new ArrayList<>();
        for (var ref : candidates) {
            if (ref.documentVersionId().equals(validChunkVersions.get(ref.chunkId()))) {
                out.add(ref);
            }
        }
        return out;
    }

    /** 仅当滚动摘要候选的新边界严格向前推进且目标消息存在时，原子更新 chat_summary。 */
    private void applySummaryCandidateIfValid(
            long studentId, long courseId, long conversationId,
            ChatData.SummaryCandidate cand, int maxAllowedSeq
    ) {
        if (cand == null || cand.summaryText() == null || cand.summaryText().isBlank()) return;
        int newSeq = cand.newThroughSeqNo();
        if (newSeq <= 0 || newSeq >= maxAllowedSeq) return;
        List<Integer> current = db.queryForList("""
                SELECT through_seq_no FROM chat_summary
                WHERE student_id = ? AND course_id = ? AND conversation_id = ?
                """, Integer.class, studentId, courseId, conversationId);
        Integer existingSeq = current.isEmpty() ? null : current.get(0);
        if (!Objects.equals(existingSeq, cand.oldThroughSeqNo())) return;
        if (existingSeq != null && newSeq <= existingSeq) return;
        // 核验外键引用的消息 seq_no 真实存在
        boolean seqExists = !db.queryForList("""
                SELECT seq_no FROM chat_message
                WHERE student_id = ? AND course_id = ? AND conversation_id = ? AND seq_no = ?
                """, Integer.class, studentId, courseId, conversationId, newSeq).isEmpty();
        if (!seqExists) return;

        String cleanSummary = cand.summaryText().strip();
        if (cleanSummary.length() > 4000) cleanSummary = cleanSummary.substring(0, 4000);
        db.update("""
                INSERT INTO chat_summary(student_id, course_id, conversation_id, through_seq_no, summary_text)
                VALUES (?, ?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE through_seq_no = VALUES(through_seq_no), summary_text = VALUES(summary_text)
                """, studentId, courseId, conversationId, newSeq, cleanSummary);
    }

    /** 批量加载一组消息的引用记录，并按当前课程发布状态、资料版本状态与学生预览授权实时计算预览标记与句级摘录。 */
    private Map<Long, List<ChatData.CitationView>> loadCitationsForMessages(
            long studentId, long courseId, long conversationId, List<Long> messageIds,
            Map<Long, String> replyContents, boolean coursePublished
    ) {
        if (messageIds == null || messageIds.isEmpty()) return Map.of();
        String placeholders = String.join(",", Collections.nCopies(messageIds.size(), "?"));
        List<Object> params = new ArrayList<>();
        params.add(studentId);
        params.add(courseId);
        params.add(conversationId);
        params.addAll(messageIds);

        Map<Long, List<ChatData.CitationView>> map = new HashMap<>();
        db.query("""
                SELECT c.id AS cid, c.reply_message_id, c.citation_order, c.document_version_id, c.chunk_id,
                  v.document_id, v.title AS doc_title, v.source_format, v.parsed_file_key, v.student_preview_allowed, v.review_status, v.index_status,
                  d.availability_status, d.current_version_id,
                  k.pdf_page_from, k.pdf_page_to, k.printed_page_label, k.title AS chunk_title, k.kind, k.asset_id, k.content AS chunk_content
                FROM chat_message_citation c
                JOIN knowledge_chunk k ON k.course_id = c.course_id AND k.document_version_id = c.document_version_id AND k.id = c.chunk_id
                JOIN document_version v ON v.course_id = c.course_id AND v.id = c.document_version_id
                JOIN course_document d ON d.course_id = v.course_id AND d.id = v.document_id
                WHERE c.student_id = ? AND c.course_id = ? AND c.conversation_id = ?
                  AND c.reply_message_id IN (""" + placeholders + ") ORDER BY c.citation_order",
                rs -> {
                    long msgId = rs.getLong("reply_message_id");
                    boolean docValid = coursePublished
                            && "ACTIVE".equals(rs.getString("availability_status"))
                            && Objects.equals(rs.getObject("current_version_id", Long.class), rs.getLong("document_version_id"))
                            && "APPROVED".equals(rs.getString("review_status"))
                            && "READY".equals(rs.getString("index_status"));
                    boolean canPreview = docValid && rs.getBoolean("student_preview_allowed");
                    String assetId = rs.getString("asset_id");
                    boolean canPreviewFigure = canPreview && assetId != null && !assetId.isBlank();
                    String chunkKind = rs.getString("kind");
                    String figureLabel = "FIGURE".equals(chunkKind) ? rs.getString("chunk_title") : null;
                    String sectionTitle = extractSectionTitle(rs.getString("chunk_title"));
                    String fmt = rs.getString("source_format");
                    String sourceFormat = (fmt == null || fmt.isBlank()) ? "PDF" : fmt;
                    String printed = rs.getString("printed_page_label");
                    if (canPreview && "PDF".equals(sourceFormat) && (printed == null || printed.isBlank())) {
                        var pages = documentFiles.printedPages(rs.getString("parsed_file_key"));
                        printed = pages.get(rs.getInt("pdf_page_from"));
                        String end = pages.get(rs.getInt("pdf_page_to"));
                        if (printed != null && end != null && !end.equals(printed)) printed += "–" + end;
                    }
                    String quoteText = canPreview
                            ? CitationQuoteExtractor.extractQuote(
                                    rs.getString("chunk_content"),
                                    chunkKind,
                                    replyContents == null ? null : replyContents.get(msgId),
                                    rs.getInt("citation_order"))
                            : null;
                    map.computeIfAbsent(msgId, k -> new ArrayList<>()).add(new ChatData.CitationView(
                            rs.getString("cid"),
                            rs.getString("document_id"),
                            rs.getString("document_version_id"),
                            rs.getString("doc_title"),
                            rs.getInt("pdf_page_from"),
                            rs.getInt("pdf_page_to"),
                            printed,
                            figureLabel,
                            canPreviewFigure ? assetId : null,
                            canPreview,
                            canPreviewFigure,
                            sourceFormat,
                            DocumentFiles.previewTypeOf(sourceFormat),
                            sectionTitle,
                            quoteText
                    ));
                }, params.toArray());
        return map;
    }

    /** 提取可供前端展示与定位的有效小节标题，过滤掉兜底物理页/逻辑节占位标题。 */
    private static String extractSectionTitle(String rawChunkTitle) {
        if (rawChunkTitle == null) return null;
        String cleaned = rawChunkTitle.strip();
        if (cleaned.isEmpty() || cleaned.matches("^(?:PDF\\s*第\\s*\\d+\\s*页|第\\s*\\d+\\s*节)$")) {
            return null;
        }
        return cleaned;
    }

    /** 阶段 2 调用 AI 失败时清理阶段 1 预写入的孤立提问（若其后尚无新消息）并立即释放会话锁。 */
    private void abortPreparedTurnQuietly(long studentId, long courseId, long conversationId, String turnId, long userMessageId) {
        try {
            tx.executeWithoutResult(status -> {
                Integer afterCnt = db.queryForObject("""
                        SELECT COUNT(*) FROM chat_message
                        WHERE student_id = ? AND course_id = ? AND conversation_id = ? AND id > ?
                        """, Integer.class, studentId, courseId, conversationId, userMessageId);
                if (afterCnt != null && afterCnt == 0) {
                    db.update("""
                            DELETE FROM chat_message
                            WHERE student_id = ? AND course_id = ? AND conversation_id = ? AND id = ? AND speaker = 'STUDENT'
                            """, studentId, courseId, conversationId, userMessageId);
                }
                db.update("""
                        UPDATE chat_conversation
                        SET active_turn_id = NULL, active_turn_expires_at = NULL
                        WHERE student_id = ? AND course_id = ? AND id = ? AND active_turn_id = ?
                        """, studentId, courseId, conversationId, turnId);
            });
        } catch (Exception ex) {
            log.warn("Failed to abort prepared conversation turn convId={} turnId={}", conversationId, turnId);
        }
    }

    /** 异常或超时时安静释放本轮持有的会话锁，确保后续请求不被卡死。 */
    private void releaseTurnLockQuietly(long studentId, long courseId, long conversationId, String turnId) {
        try {
            tx.executeWithoutResult(status -> db.update("""
                    UPDATE chat_conversation
                    SET active_turn_id = NULL, active_turn_expires_at = NULL
                    WHERE student_id = ? AND course_id = ? AND id = ? AND active_turn_id = ?
                    """, studentId, courseId, conversationId, turnId));
        } catch (Exception ex) {
            log.warn("Failed to release conversation turn lock convId={} turnId={}", conversationId, turnId);
        }
    }

    /** 按外键依赖顺序彻底清理指定会话的引用、摘要、消息与会话主行。 */
    private void purgeConversation(long studentId, long courseId, long conversationId) {
        db.update("DELETE FROM chat_message_citation WHERE student_id = ? AND course_id = ? AND conversation_id = ?",
                studentId, courseId, conversationId);
        db.update("DELETE FROM chat_summary WHERE student_id = ? AND course_id = ? AND conversation_id = ?",
                studentId, courseId, conversationId);
        db.update("DELETE FROM chat_message WHERE student_id = ? AND course_id = ? AND conversation_id = ?",
                studentId, courseId, conversationId);
        db.update("DELETE FROM chat_conversation WHERE student_id = ? AND course_id = ? AND id = ?",
                studentId, courseId, conversationId);
    }

    /** 将数据库消息行与动态引用组装为公开消息视图。 */
    private ChatData.MessageView toMessageView(DbMessageRow row, List<ChatData.CitationView> citations) {
        ParsedMeta meta = parseMeta(row.metadataJson());
        return new ChatData.MessageView(
                Long.toString(row.id()),
                row.seqNo(),
                row.speaker(),
                row.messageType(),
                row.content(),
                row.createdAt(),
                citations,
                meta.practiceQuestions(),
                meta.dataBasis(),
                meta.outcome(),
                meta.intent()
        );
    }

    /** 解析消息元数据 JSON 中的即时练习、数据依据、结论与意图字段。 */
    private ParsedMeta parseMeta(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) return new ParsedMeta(List.of(), null, null, null);
        try {
            JsonNode node = json.readTree(rawJson);
            List<ChatData.PracticeQuestionView> pqs = new ArrayList<>();
            if (node.has("practiceQuestions") && node.get("practiceQuestions").isArray()) {
                for (JsonNode item : node.get("practiceQuestions")) {
                    pqs.add(json.treeToValue(item, ChatData.PracticeQuestionView.class));
                }
            }
            ChatData.DataBasis basis = node.has("dataBasis") && !node.get("dataBasis").isNull()
                    ? json.treeToValue(node.get("dataBasis"), ChatData.DataBasis.class) : null;
            String outcome = node.has("outcome") && !node.get("outcome").isNull() ? node.get("outcome").asString() : null;
            String intent = node.has("intent") && !node.get("intent").isNull() ? node.get("intent").asString() : null;
            return new ParsedMeta(pqs, basis, outcome, intent);
        } catch (Exception ex) {
            return new ParsedMeta(List.of(), null, null, null);
        }
    }

    /** 校验会话属于当前学生与课程。 */
    private boolean conversationExists(long studentId, long courseId, long conversationId) {
        return !db.queryForList(
                "SELECT id FROM chat_conversation WHERE student_id = ? AND course_id = ? AND id = ?",
                Long.class, studentId, courseId, conversationId).isEmpty();
    }

    /** 校验课程为 PUBLISHED 状态；已下架返回 409 COURSE_UNAVAILABLE，草稿或不存在返回 404。 */
    private void requirePublishedCourse(long courseId) {
        String status = loadCourseStatus(courseId);
        if (status == null || "DRAFT".equals(status)) throw ChatError.notFound();
        if (!"PUBLISHED".equals(status)) {
            throw new ChatError(HttpStatus.CONFLICT, "COURSE_UNAVAILABLE", "该课程当前不可访问",
                    "课程已下架，无法新建会话或继续提问；请前往「我的学习」只读回看历史对话。");
        }
    }

    /** 查询课程状态。 */
    private String loadCourseStatus(long courseId) {
        var rows = db.queryForList("SELECT status FROM course WHERE id = ?", String.class, courseId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 解析可选正整数字符串标识。 */
    private static Long parseOptionalId(String raw) {
        if (raw == null || raw.isBlank()) return null;
        if (!raw.matches("^[1-9][0-9]{0,18}$")) {
            throw new ChatError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "参数标识格式无效。");
        }
        return Long.parseLong(raw);
    }

    /** 校验必须提供非空幂等键。 */
    private static void requireIdempotencyKey(String key) {
        if (key == null || key.isBlank() || key.length() > 128) throw ChatError.missingIdempotencyKey();
    }

    /** 查询既有幂等回执，同键不同内容返回 409。 */
    private String findReceipt(long actorId, String scope, String op, String key, String digest) {
        List<String[]> rows = db.query("""
                SELECT request_digest, CAST(response_json AS CHAR)
                FROM operation_request
                WHERE actor_id = ? AND scope_key = ? AND operation_type = ? AND request_key = ?
                """, (rs, n) -> new String[]{rs.getString(1), rs.getString(2)}, actorId, scope, op, key);
        if (rows.isEmpty()) return null;
        if (!Objects.equals(rows.get(0)[0], digest)) throw ChatError.idempotencyConflict();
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

    /** 写入会话操作审计日志。 */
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

    /** 计算请求体 SHA-256 摘要用于幂等校验。 */
    private String digestJson(Object obj) {
        try {
            byte[] bytes = json.writeValueAsString(obj).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** 承载经权限校验后可返回给浏览器的 PDF 或裁片图片资源。 */
    public record MediaFile(FileSystemResource resource, MediaType mediaType) {}

    /** 保存阶段 1 校验后的规范化输入与可选章节编号。 */
    private record ValidatedTurnInput(String cleanText, Long chapterId) {}

    /** 保存阶段 1 准备好的提问消息与历史上下文。 */
    private record PreparedTurn(DbMessageRow userMessage, ChatData.ConversationHistory history) {}

    /** 映射数据库中的会话行锁字段。 */
    private record DbConvLock(long id, String title, String activeTurnId, Instant activeTurnExpiresAt) {}

    /** 映射数据库中的会话滚动摘要行。 */
    private record DbSummary(int throughSeqNo, String summaryText) {}

    /** 映射数据库中的会话消息行。 */
    private record DbMessageRow(long id, int seqNo, String speaker, String messageType, String content, String metadataJson, Instant createdAt) {}

    /** 映射预览文件权限查询结果。 */
    private record DbPreviewFile(String fileKey, boolean studentPreviewAllowed, boolean validPublished) {}

    /** 承载从消息 metadata_json 中解析出的结构化附加字段。 */
    private record ParsedMeta(List<ChatData.PracticeQuestionView> practiceQuestions, ChatData.DataBasis dataBasis, String outcome, String intent) {}
}

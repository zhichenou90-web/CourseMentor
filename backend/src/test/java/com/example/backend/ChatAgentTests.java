package com.example.backend;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 验证 M4 课程会话隔离、单轮并发锁、引用复核、受权裁片预览、AI 即时题隔离、滚动摘要推进及课程下架只读回看。 */
@SpringBootTest(properties = "app.document-jobs.enabled=false")
@AutoConfigureMockMvc
class ChatAgentTests {
    @TempDir static Path storage;
    private static HttpServer mockAi;
    private static final AtomicReference<String> nextAgentResponse = new AtomicReference<>();
    private static final AtomicReference<String> nextStreamPayload = new AtomicReference<>("");
    private static final AtomicReference<Integer> nextStreamStatus = new AtomicReference<>(200);
    private static final AtomicReference<String> lastStreamRequestJson = new AtomicReference<>("");

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    @Autowired PasswordEncoder passwords;

    /** 启动本地轻量 HTTP 替身模拟 FastAPI /internal/v1/agent/executions 响应。 */
    @BeforeAll
    static void startMockAi() throws Exception {
        mockAi = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockAi.createContext("/internal/v1/agent/executions", exchange -> {
            byte[] body = nextAgentResponse.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        mockAi.createContext("/internal/v1/agent/executions/stream", exchange -> {
            lastStreamRequestJson.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            int code = nextStreamStatus.get();
            byte[] body = nextStreamPayload.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", code >= 400 ? "application/json" : "text/event-stream;charset=UTF-8");
            exchange.sendResponseHeaders(code, body.length);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        mockAi.start();
    }

    /** 关闭本地模拟 AI 服务。 */
    @AfterAll
    static void stopMockAi() {
        if (mockAi != null) mockAi.stop(0);
    }

    /** 将测试数据根目录与 AI 内部地址指向隔离临时路径和本地模拟端口。 */
    @DynamicPropertySource
    static void configureProps(DynamicPropertyRegistry registry) {
        registry.add("app.storage.data-root", () -> storage.toString());
        registry.add("app.ai.base-url", () -> "http://127.0.0.1:" + mockAi.getAddress().getPort());
    }

    /** 端到端验证会话问答、跨生隔离、引用过滤、受权裁片、并发锁、摘要边界、下架只读与批量删除。 */
    @Test
    void fullChatLifecycleIsolationCitationsSummaryAndDelete() throws Exception {
        var studentA = signIn("STUDENT");
        var studentB = signIn("STUDENT");
        long courseA = createPublishedCourse("数据结构与算法-聊天测试");
        long courseB = createPublishedCourse("对照课程-聊天测试");
        try {
            var docA = seedPublishedChunkWithAsset(courseA);
            var docB = seedPublishedChunkWithAsset(courseB);

            // 1. 新建会话与幂等重放
            var convResp = json.readTree(mvc.perform(post("/api/v1/me/courses/" + courseA + "/conversations")
                            .session(studentA).header("X-CSRF-Token", csrf(studentA)).header("Idempotency-Key", "conv-1")
                            .contentType("application/json").content(json.writeValueAsBytes(Map.of("title", "线性表答疑"))))
                    .andExpect(status().isCreated())
                    .andReturn().getResponse().getContentAsByteArray()).at("/data");
            String convId = convResp.at("/conversationId").asString();

            // 学生 B 访问学生 A 的会话必须返回统一 404
            mvc.perform(get("/api/v1/me/courses/" + courseA + "/conversations/" + convId + "/messages").session(studentB))
                    .andExpect(status().isNotFound());

            // 2. 执行第 1 轮 AI 问答（模拟 Agent 同时返回课程 A 有效引用 + 故意混入课程 B 伪造引用 + 1 道 AI 即时练习题）
            nextAgentResponse.set(json.writeValueAsString(Map.of("data", Map.of(
                    "executionId", "exec-mock",
                    "intent", "practice_generation",
                    "outcome", "ANSWERED",
                    "answer", "已依据 [E1] 生成 1 道 AI 即时单选题。",
                    "evidenceRefs", List.of(
                            Map.of("evidenceNo", "E1", "documentVersionId", Long.toString(docA.versionId), "chunkId", Long.toString(docA.chunkId)),
                            Map.of("evidenceNo", "E2", "documentVersionId", Long.toString(docB.versionId), "chunkId", Long.toString(docB.chunkId))
                    ),
                    "practiceQuestions", List.of(Map.of(
                            "questionNo", 1,
                            "stem", "单链表已知前驱时插入复杂度？",
                            "options", List.of(Map.of("key", "A", "text", "O(1)"), Map.of("key", "B", "text", "O(n)")),
                            "referenceOptionKey", "A",
                            "explanation", "直接修改指针。",
                            "difficulty", "EASY",
                            "citationIds", List.of("E1")
                    ))
            ))));

            var turn1 = json.readTree(mvc.perform(post("/api/v1/me/courses/" + courseA + "/conversations/" + convId + "/turns")
                            .session(studentA).header("X-CSRF-Token", csrf(studentA)).header("Idempotency-Key", "turn-key-1")
                            .contentType("application/json").content(json.writeValueAsBytes(Map.of("text", "出一道单链表题"))))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.data.assistantMessage.citations.length()").value(1))
                    .andExpect(jsonPath("$.data.assistantMessage.citations[0].canPreview").value(true))
                    .andExpect(jsonPath("$.data.assistantMessage.citations[0].canPreviewFigure").value(true))
                    .andExpect(jsonPath("$.data.assistantMessage.practiceQuestions.length()").value(1))
                    .andReturn().getResponse().getContentAsByteArray()).at("/data");

            String citeId = turn1.at("/assistantMessage/citations/0/citationId").asString();
            String figAssetId = turn1.at("/assistantMessage/citations/0/figureAssetId").asString();
            // 确认 AI 即时练习绝不写入正式题库表
            Long formalQuestions = db.queryForObject("SELECT COUNT(*) FROM question WHERE course_id = ?", Long.class, courseA);
            assertThat(formalQuestions).isEqualTo(0L);

            // 同幂等键重复提交应原样回放同一轮消息
            mvc.perform(post("/api/v1/me/courses/" + courseA + "/conversations/" + convId + "/turns")
                            .session(studentA).header("X-CSRF-Token", csrf(studentA)).header("Idempotency-Key", "turn-key-1")
                            .contentType("application/json").content(json.writeValueAsBytes(Map.of("text", "出一道单链表题"))))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.data.turnId").value(turn1.at("/turnId").asString()));

            // 3. 验证引用 PDF 与受权示意图裁片预览
            mvc.perform(get("/api/v1/me/courses/" + courseA + "/conversations/" + convId + "/citations/" + citeId + "/preview")
                            .session(studentA))
                    .andExpect(status().isOk())
                    .andExpect(content().contentType("application/pdf"));
            mvc.perform(get("/api/v1/courses/" + courseA + "/document-assets/" + figAssetId).session(studentA))
                    .andExpect(status().isOk())
                    .andExpect(content().contentType("image/png"));

            // 4. 验证同一会话并发锁：模拟进行中的 active_turn_id，另一新键请求必须返回 409 CONVERSATION_BUSY
            db.update("UPDATE chat_conversation SET active_turn_id = 'busy-1', active_turn_expires_at = ? WHERE id = ?",
                    Timestamp.from(Instant.now().plusSeconds(60)), Long.parseLong(convId));
            mvc.perform(post("/api/v1/me/courses/" + courseA + "/conversations/" + convId + "/turns")
                            .session(studentA).header("X-CSRF-Token", csrf(studentA)).header("Idempotency-Key", "turn-key-busy")
                            .contentType("application/json").content(json.writeValueAsBytes(Map.of("text", "并发第二问"))))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("CONVERSATION_BUSY"));
            db.update("UPDATE chat_conversation SET active_turn_id = NULL, active_turn_expires_at = NULL WHERE id = ?",
                    Long.parseLong(convId));

            // 5. 第 2 轮返回合法滚动摘要候选（覆盖 seqNo=2），验证 chat_summary 成功落库
            nextAgentResponse.set(json.writeValueAsString(Map.of("data", Map.of(
                    "executionId", "exec-mock-2",
                    "intent", "course_qa",
                    "outcome", "ANSWERED",
                    "answer", "单链表支持 O(1) 指针插入。",
                    "evidenceRefs", List.of(),
                    "summaryCandidate", Map.of("newThroughSeqNo", 2, "summaryText", "首轮围绕单链表插入出题。")
            ))));
            mvc.perform(post("/api/v1/me/courses/" + courseA + "/conversations/" + convId + "/turns")
                            .session(studentA).header("X-CSRF-Token", csrf(studentA)).header("Idempotency-Key", "turn-key-2")
                            .contentType("application/json").content(json.writeValueAsBytes(Map.of("text", "总结一下单链表插入"))))
                    .andExpect(status().isCreated());
            Integer throughSeq = db.queryForObject(
                    "SELECT through_seq_no FROM chat_summary WHERE conversation_id = ?", Integer.class, Long.parseLong(convId));
            assertThat(throughSeq).isEqualTo(2);

            // 6. 课程下架后：禁止继续提问（409 COURSE_UNAVAILABLE），既有会话与消息继续只读可见，引用预览自动关闭
            db.update("UPDATE course SET status = 'UNPUBLISHED' WHERE id = ?", courseA);
            mvc.perform(post("/api/v1/me/courses/" + courseA + "/conversations/" + convId + "/turns")
                            .session(studentA).header("X-CSRF-Token", csrf(studentA)).header("Idempotency-Key", "turn-after-unpub")
                            .contentType("application/json").content(json.writeValueAsBytes(Map.of("text", "下架后继续问"))))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("COURSE_UNAVAILABLE"));
            mvc.perform(get("/api/v1/me/courses/" + courseA + "/conversations/" + convId + "/messages").session(studentA))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.readOnly").value(true))
                    .andExpect(jsonPath("$.data.items.length()").value(4))
                    .andExpect(jsonPath("$.data.items[1].citations[0].canPreview").value(false));
            mvc.perform(get("/api/v1/courses/" + courseA + "/document-assets/" + figAssetId).session(studentA))
                    .andExpect(status().is4xxClientError());

            // 7. 删除会话彻底清理消息与摘要，且无法再次读取
            mvc.perform(delete("/api/v1/me/courses/" + courseA + "/conversations/" + convId)
                            .session(studentA).header("X-CSRF-Token", csrf(studentA)))
                    .andExpect(status().isNoContent());
            mvc.perform(get("/api/v1/me/courses/" + courseA + "/conversations/" + convId + "/messages").session(studentA))
                    .andExpect(status().isNotFound());
        } finally {
            cleanupCourseData(courseA);
            cleanupCourseData(courseB);
            db.update("DELETE FROM app_user WHERE login_name LIKE 'chat-test-%'");
        }
    }

    /** 验证流式问答在 accepted 后超时会回滚预写入提问与锁、完成提交支持幂等回放、且页级锚点严格受课程归属校验。 */
    @Test
    void streamFailureRollbackAndPageFocusValidation() throws Exception {
        var studentA = signIn("STUDENT");
        long courseA = createPublishedCourse("数据结构-流式测试A");
        long courseB = createPublishedCourse("对照课程-流式测试B");
        try {
            var docA = seedPublishedChunkWithAsset(courseA);
            var docB = seedPublishedChunkWithAsset(courseB);

            String convId = json.readTree(mvc.perform(post("/api/v1/me/courses/" + courseA + "/conversations")
                            .session(studentA).header("X-CSRF-Token", csrf(studentA)).header("Idempotency-Key", "stream-conv-1")
                            .contentType("application/json").content(json.writeValueAsBytes(Map.of("title", "流式回滚与页级锚点"))))
                    .andExpect(status().isCreated()).andReturn().getResponse().getContentAsByteArray())
                    .at("/data/conversationId").asString();

            // 1. 模拟已写入 accepted 帧后下游 AI 返回 504 超时，校验后端异步流清理预写入提问并释放会话并发锁
            nextStreamStatus.set(504);
            nextStreamPayload.set("{\"detail\":\"timeout\"}");
            var failResult = mvc.perform(post("/api/v1/me/courses/" + courseA + "/conversations/" + convId + "/turns/stream")
                            .session(studentA).header("X-CSRF-Token", csrf(studentA)).header("Idempotency-Key", "stream-fail-key")
                            .contentType("application/json").content(json.writeValueAsBytes(Map.of("text", "第1页讲了什么"))))
                    .andExpect(request().asyncStarted())
                    .andReturn();
            String failSse = mvc.perform(asyncDispatch(failResult))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            assertThat(failSse).contains("event: accepted").contains("event: error").contains("AI_TIMEOUT");

            mvc.perform(get("/api/v1/me/courses/" + courseA + "/conversations/" + convId + "/messages").session(studentA))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.items.length()").value(0));
            String lockOwner = db.queryForObject(
                    "SELECT active_turn_id FROM chat_conversation WHERE id = ?", String.class, Long.parseLong(convId));
            assertThat(lockOwner).isNull();

            // 2. 携带合法 pageFocus 成功流式落库并向 Agent 透传版本与页码，随后同键重放走幂等 done 帧
            String resultJson = json.writeValueAsString(Map.of(
                    "executionId", "exec-stream-ok",
                    "intent", "course_qa",
                    "outcome", "ANSWERED",
                    "answer", "第 1 页介绍了单链表指针示意图。",
                    "evidenceRefs", List.of(Map.of("versionId", Long.toString(docA.versionId()), "chunkId", Long.toString(docA.chunkId())))
            ));
            nextStreamStatus.set(200);
            nextStreamPayload.set(
                    "event: status\n"
                            + "data: {\"stage\":\"retrieving\",\"label\":\"正在定位教材第 1 页原文与图示…\"}\n\n"
                            + "event: delta\n"
                            + "data: {\"text\":\"第 1 页\"}\n\n"
                            + "event: result\n"
                            + "data: " + resultJson + "\n\n"
            );
            String okBody = json.writeValueAsString(Map.of(
                    "text", "请讲解第 1 页示意图",
                    "pageFocus", Map.of("versionId", Long.toString(docA.versionId()), "pdfPage", 1)
            ));
            var okResult = mvc.perform(post("/api/v1/me/courses/" + courseA + "/conversations/" + convId + "/turns/stream")
                            .session(studentA).header("X-CSRF-Token", csrf(studentA)).header("Idempotency-Key", "stream-ok-key")
                            .contentType("application/json").content(okBody))
                    .andExpect(request().asyncStarted())
                    .andReturn();
            String okSse = mvc.perform(asyncDispatch(okResult))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            assertThat(okSse).contains("event: accepted").contains("event: status").contains("event: delta").contains("event: done");
            assertThat(lastStreamRequestJson.get())
                    .contains("\"versionId\":\"" + docA.versionId() + "\"")
                    .contains("\"pdfPage\":1");

            var replayResult = mvc.perform(post("/api/v1/me/courses/" + courseA + "/conversations/" + convId + "/turns/stream")
                            .session(studentA).header("X-CSRF-Token", csrf(studentA)).header("Idempotency-Key", "stream-ok-key")
                            .contentType("application/json").content(okBody))
                    .andExpect(request().asyncStarted())
                    .andReturn();
            String replaySse = mvc.perform(asyncDispatch(replayResult))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            assertThat(replaySse).contains("event: done");
            mvc.perform(get("/api/v1/me/courses/" + courseA + "/conversations/" + convId + "/messages").session(studentA))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.items.length()").value(2));

            // 3. 跨课程伪造 pageFocus.versionId 必须被拒绝（422 INVALID_FILTER）
            mvc.perform(post("/api/v1/me/courses/" + courseA + "/conversations/" + convId + "/turns")
                            .session(studentA).header("X-CSRF-Token", csrf(studentA)).header("Idempotency-Key", "stream-cross-page")
                            .contentType("application/json").content(json.writeValueAsBytes(Map.of(
                                    "text", "跨课程页级试探",
                                    "pageFocus", Map.of("versionId", Long.toString(docB.versionId()), "pdfPage", 1)
                            ))))
                    .andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.code").value("INVALID_FILTER"));
        } finally {
            cleanupCourseData(courseA);
            cleanupCourseData(courseB);
            db.update("DELETE FROM app_user WHERE login_name LIKE 'chat-test-%'");
        }
    }

    /** 保存测试资料夹具标识。 */
    private record SeededDoc(long versionId, long chunkId, long assetId) {}

    /** 创建已发布测试课程。 */
    private long createPublishedCourse(String title) {
        String code = "chat-" + UUID.randomUUID();
        db.update("INSERT INTO course(course_code, title, status) VALUES (?, ?, 'PUBLISHED')", code, title);
        return db.queryForObject("SELECT id FROM course WHERE course_code = ?", Long.class, code);
    }

    /** 为课程创建已发布资料版本、PDF 原件、裁片图与已审核切片。 */
    private SeededDoc seedPublishedChunkWithAsset(long courseId) throws Exception {
        db.update("INSERT INTO chapter(course_id, title) VALUES (?, '线性表')", courseId);
        long chId = db.queryForObject("SELECT id FROM chapter WHERE course_id = ?", Long.class, courseId);
        db.update("INSERT INTO knowledge_point(course_id, chapter_id, title) VALUES (?, ?, '单链表')", courseId, chId);
        long kpId = db.queryForObject("SELECT id FROM knowledge_point WHERE chapter_id = ?", Long.class, chId);
        db.update("INSERT INTO course_document(course_id, chapter_id) VALUES (?, ?)", courseId, chId);
        long docId = db.queryForObject("SELECT id FROM course_document WHERE course_id = ?", Long.class, courseId);

        String pdfKey = "raw/" + UUID.randomUUID() + ".pdf";
        Path pdfPath = storage.resolve(pdfKey);
        Files.createDirectories(pdfPath.getParent());
        Files.write(pdfPath, "%PDF-1.4\n%%EOF\n".getBytes(StandardCharsets.US_ASCII));

        db.update("""
                INSERT INTO document_version(course_id, document_id, version_no, title, original_file_key,
                  source_note, license_note, local_demo_use, student_preview_allowed,
                  external_text_processing_allowed, external_image_processing_allowed, review_status, index_status)
                VALUES (?, ?, 1, '数据结构讲义', ?, '自编', '授权', 1, 1, 1, 1, 'APPROVED', 'READY')
                """, courseId, docId, pdfKey);
        long verId = db.queryForObject("SELECT id FROM document_version WHERE document_id = ?", Long.class, docId);
        db.update("UPDATE course_document SET current_version_id = ? WHERE id = ?", verId, docId);

        String assetKey = "parsed/assets/" + UUID.randomUUID() + ".png";
        Path assetPath = storage.resolve(assetKey);
        Files.createDirectories(assetPath.getParent());
        Files.write(assetPath, new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0});
        db.update("""
                INSERT INTO document_asset(course_id, document_version_id, asset_key, asset_type, pdf_page, file_key, extract_source)
                VALUES (?, ?, 'p1-fig-1', 'FIGURE', 1, ?, 'VECTOR_CROP')
                """, courseId, verId, assetKey);
        long assetId = db.queryForObject("SELECT id FROM document_asset WHERE document_version_id = ?", Long.class, verId);

        db.update("""
                INSERT INTO knowledge_chunk(course_id, document_version_id, chapter_id, knowledge_point_id, asset_id,
                  chunk_no, title, kind, content, pdf_page_from, pdf_page_to, review_status, is_enabled)
                VALUES (?, ?, ?, ?, ?, 1, '图 2.1 单链表', 'FIGURE', '单链表指针示意图说明', 1, 1, 'APPROVED', 1)
                """, courseId, verId, chId, kpId, assetId);
        long chunkId = db.queryForObject("SELECT id FROM knowledge_chunk WHERE document_version_id = ?", Long.class, verId);
        return new SeededDoc(verId, chunkId, assetId);
    }

    /** 清理非回滚集成测试写入的隔离测试课程及其全部子表记录。 */
    private void cleanupCourseData(long courseId) {
        db.update("DELETE FROM chat_message_citation WHERE course_id = ?", courseId);
        db.update("DELETE FROM chat_summary WHERE course_id = ?", courseId);
        db.update("DELETE FROM chat_message WHERE course_id = ?", courseId);
        db.update("DELETE FROM chat_conversation WHERE course_id = ?", courseId);
        db.update("DELETE FROM audit_event WHERE course_id = ?", courseId);
        db.update("DELETE FROM operation_request WHERE scope_key LIKE ?", "course:" + courseId + ":%");
        db.update("UPDATE course_document SET current_version_id = NULL WHERE course_id = ?", courseId);
        db.update("DELETE FROM knowledge_chunk WHERE course_id = ?", courseId);
        db.update("DELETE FROM document_asset WHERE course_id = ?", courseId);
        db.update("DELETE FROM document_version WHERE course_id = ?", courseId);
        db.update("DELETE FROM course_document WHERE course_id = ?", courseId);
        db.update("DELETE FROM knowledge_point WHERE course_id = ?", courseId);
        db.update("DELETE FROM chapter WHERE course_id = ?", courseId);
        db.update("DELETE FROM course WHERE id = ?", courseId);
    }

    /** 创建并登录测试账号，测试后由外层或独立命名隔离。 */
    private MockHttpSession signIn(String role) throws Exception {
        String name = "chat-test-" + UUID.randomUUID();
        String password = UUID.randomUUID().toString();
        db.update("INSERT INTO app_user(login_name, display_name, role, password_hash) VALUES (?, ?, ?, ?)",
                name, role, role, passwords.encode(password));
        var session = new MockHttpSession();
        mvc.perform(post("/api/v1/auth/login").session(session).header("X-CSRF-Token", csrf(session))
                        .contentType("application/json")
                        .content(json.writeValueAsBytes(Map.of("loginName", name, "password", password))))
                .andExpect(status().isOk());
        return session;
    }

    /** 获取当前会话的 CSRF 请求头令牌。 */
    private String csrf(MockHttpSession session) throws Exception {
        return json.readTree(mvc.perform(get("/api/v1/auth/csrf").session(session))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray())
                .at("/data/csrfToken").asString();
    }
}

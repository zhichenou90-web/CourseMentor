package com.example.backend;

import com.example.backend.common.web.AiRateLimitException;
import com.example.backend.common.web.AiTrafficGuard;
import com.example.backend.config.AppProperties;
import com.example.backend.module.auth.LoginRateLimiter;
import com.example.backend.module.chat.ChatData;
import com.example.backend.module.chat.ChatService;
import com.example.backend.module.rag.ExecutionRegistry;
import com.example.backend.module.rag.RagData;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.context.request.ServletWebRequest;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 验证密码登录限流、AI 配额与全局并发过载降级、资料归属修改与 Markdown 引用小节透传。
 */
@SpringBootTest(properties = "app.document-jobs.enabled=false")
@AutoConfigureMockMvc
class SecurityAndTrafficGuardTests {
    @TempDir static Path storage;
    private static HttpServer mockAi;
    private static final AtomicReference<String> nextAgentBody = new AtomicReference<>("");
    private static final AtomicInteger nextAgentDelayMs = new AtomicInteger(0);
    private static final AtomicInteger nextStreamStallMs = new AtomicInteger(0);

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    @Autowired PasswordEncoder passwords;
    @Autowired Environment env;
    @Autowired LoginRateLimiter loginRateLimiter;
    @Autowired AiTrafficGuard aiTrafficGuard;
    @Autowired ExecutionRegistry executionRegistry;
    @Autowired ChatService chatService;

    /** 启动模拟 FastAPI 服务的轻量 HTTP 替身，支持同步超时、流式停滞与降级场景测试。 */
    @BeforeAll
    static void startMockAi() throws Exception {
        mockAi = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockAi.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        mockAi.createContext("/internal/v1/agent/executions", exchange -> {
            if ("/internal/v1/agent/executions/stream".equals(exchange.getRequestURI().getPath())) {
                try {
                    exchange.getResponseHeaders().add("Content-Type", "text/event-stream;charset=UTF-8");
                    exchange.sendResponseHeaders(200, 0);
                    try (var out = exchange.getResponseBody()) {
                        out.write("event: status\ndata: {\"stage\":\"generating\",\"label\":\"模拟流式阶段\"}\n\n"
                                .getBytes(StandardCharsets.UTF_8));
                        out.flush();
                        int stall = nextStreamStallMs.get();
                        if (stall > 0) {
                            Thread.sleep(stall);
                        }
                        out.write(("event: result\ndata: " + nextAgentBody.get() + "\n\n")
                                .getBytes(StandardCharsets.UTF_8));
                        out.flush();
                    }
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                } catch (java.io.IOException ignored) {
                    // 客户端读取超时主动关闭响应流时忽略写入异常
                }
                return;
            }
            int delay = nextAgentDelayMs.get();
            if (delay > 0) {
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] body = nextAgentBody.get().getBytes(StandardCharsets.UTF_8);
            try {
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) {
                    out.write(body);
                }
            } catch (java.io.IOException ignored) {
                // 客户端超时主动关闭连接时忽略模拟服务端写出异常
            }
        });
        mockAi.start();
    }

    /** 关闭模拟 HTTP 服务。 */
    @AfterAll
    static void stopMockAi() {
        if (mockAi != null) mockAi.stop(0);
    }

    /** 配置独立存储路径与受控上游 AI 超时和限流参数。 */
    @DynamicPropertySource
    static void configureProps(DynamicPropertyRegistry registry) {
        registry.add("app.storage.data-root", () -> storage.toString());
        registry.add("app.ai.base-url", () -> "http://127.0.0.1:" + mockAi.getAddress().getPort());
        registry.add("app.ai.read-timeout-ms", () -> 450);
        registry.add("app.ai.execution-read-timeout-ms", () -> 450);
        registry.add("app.ai.stream-idle-timeout-ms", () -> 350);
        registry.add("app.ai.stream-total-timeout-ms", () -> 1500);
        registry.add("app.rate-limit.login-account-max-attempts", () -> 3);
        registry.add("app.rate-limit.login-ip-max-attempts", () -> 8);
        registry.add("app.rate-limit.login-window-seconds", () -> 60);
        registry.add("app.rate-limit.ai-user-max-requests", () -> 4);
        registry.add("app.rate-limit.ai-user-window-seconds", () -> 60);
        registry.add("app.rate-limit.ai-max-concurrent", () -> 2);
    }

    /** 验证 LoginRateLimiter 的账号/IP 限流、登录成功清除计数与滑动窗口恢复逻辑。 */
    @Test
    void loginRateLimiterEnforcesAccountAndIpWindowsAndResetsOnSuccess() {
        AppProperties props = new AppProperties(env);
        props.getRateLimit().setLoginAccountMaxAttempts(2);
        props.getRateLimit().setLoginIpMaxAttempts(4);
        props.getRateLimit().setLoginWindowSeconds(60);

        MutableClock clock = new MutableClock(Instant.parse("2026-12-14T06:00:00Z"));
        LoginRateLimiter limiter = new LoginRateLimiter(props, clock);

        limiter.recordFailure("Alice", "192.0.2.10");
        assertThat(limiter.checkBlockedRetryAfterSeconds("alice", "192.0.2.10")).isEmpty();
        limiter.recordFailure("ALICE", "192.0.2.10");
        assertThat(limiter.checkBlockedRetryAfterSeconds("alice", "192.0.2.10")).isPresent();

        // 成功后清零账号维失败计数，换同一账号不同大小写可立即恢复
        limiter.recordSuccess("alice");
        assertThat(limiter.checkBlockedRetryAfterSeconds("alice", "192.0.2.10")).isEmpty();

        // 不同账号在同一 IP 失败累计触发 IP 维限流
        limiter.recordFailure("bob", "192.0.2.10");
        limiter.recordFailure("cindy", "192.0.2.10");
        assertThat(limiter.checkBlockedRetryAfterSeconds("david", "192.0.2.10")).isPresent();

        // 窗口过期后恢复放行
        clock.advanceSeconds(61);
        assertThat(limiter.checkBlockedRetryAfterSeconds("david", "192.0.2.10")).isEmpty();
    }

    /** 验证 AiTrafficGuard 的用户级配额 429 与全局并发上限 503 及许可释放恢复。 */
    @Test
    void aiTrafficGuardEnforcesUserQuotaAndGlobalConcurrency() {
        AppProperties props = new AppProperties(env);
        props.getRateLimit().setAiUserMaxRequests(2);
        props.getRateLimit().setAiUserWindowSeconds(60);
        props.getRateLimit().setAiMaxConcurrent(1);

        MutableClock clock = new MutableClock(Instant.parse("2026-12-14T06:00:00Z"));
        AiTrafficGuard guard = new AiTrafficGuard(props, clock);

        try (var p1 = guard.acquire(101L)) {
            assertThat(p1).isNotNull();
            // 并发许可已被占用时，另一用户请求立即触发 503 AI_OVERLOADED
            assertThatThrownBy(() -> guard.acquire(202L))
                    .isInstanceOf(AiRateLimitException.class)
                    .satisfies(ex -> {
                        var err = (AiRateLimitException) ex;
                        assertThat(err.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                        assertThat(err.getCode()).isEqualTo("AI_OVERLOADED");
                    });
        }

        // 释放后，用户 101 再请求 1 次成功，第 3 次触发用户配额 429 AI_RATE_LIMITED
        try (var p2 = guard.acquire(101L)) {
            assertThat(p2).isNotNull();
        }
        assertThatThrownBy(() -> guard.acquire(101L))
                .isInstanceOf(AiRateLimitException.class)
                .satisfies(ex -> {
                    var err = (AiRateLimitException) ex;
                    assertThat(err.getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
                    assertThat(err.getCode()).isEqualTo("AI_RATE_LIMITED");
                });
    }

    /** 验证密码登录端到端限流返回 429 RATE_LIMITED + Retry-After。 */
    @Test
    void passwordLoginEndpointRateLimitsRepeatedFailures() throws Exception {
        loginRateLimiter.reset();
        String loginName = "rl-user-" + UUID.randomUUID();
        String password = UUID.randomUUID().toString();
        db.update("INSERT INTO app_user(login_name, display_name, role, password_hash) VALUES (?, ?, 'STUDENT', ?)",
                loginName, "限流测试用户", passwords.encode(password));
        try {
            var session = new MockHttpSession();
            for (int i = 0; i < 3; i++) {
                mvc.perform(post("/api/v1/auth/login")
                                .session(session)
                                .header("X-CSRF-Token", csrf(session))
                                .contentType("application/json")
                                .content(json.writeValueAsBytes(Map.of("loginName", loginName, "password", "wrong-pass"))))
                        .andExpect(status().isUnauthorized())
                        .andExpect(jsonPath("$.code").value("LOGIN_FAILED"));
            }

            // 第 4 次即使提交正确密码，也必须已被 429 拦截
            mvc.perform(post("/api/v1/auth/login")
                            .session(session)
                            .header("X-CSRF-Token", csrf(session))
                            .contentType("application/json")
                            .content(json.writeValueAsBytes(Map.of("loginName", loginName, "password", password))))
                    .andExpect(status().isTooManyRequests())
                    .andExpect(header().exists("Retry-After"))
                    .andExpect(jsonPath("$.code").value("RATE_LIMITED"));
        } finally {
            loginRateLimiter.reset();
            db.update("DELETE FROM app_user WHERE login_name = ?", loginName);
        }
    }

    /** 验证资料归属修改接口、越权/跨课拦截、切片归属保留，以及 Markdown 引用透传与 AI 超时/限流降级。 */
    @Test
    void documentChapterUpdateMarkdownCitationAndAiTimeoutGuard() throws Exception {
        loginRateLimiter.reset();
        aiTrafficGuard.resetQuotas();
        var admin = signIn("ADMIN");
        var student = signIn("STUDENT");

        long courseA = createPublishedCourse("Python 归属与引用测试A");
        long courseB = createPublishedCourse("对照课程B");
        try {
            // 1. 初始化课程章节与 Markdown 资料（先挂在整门课程 NULL 下）
            db.update("INSERT INTO chapter(course_id, title, sort_order) VALUES (?, '第5章 函数与作用域', 5)", courseA);
            long chA5 = db.queryForObject("SELECT id FROM chapter WHERE course_id = ?", Long.class, courseA);
            db.update("INSERT INTO knowledge_point(course_id, chapter_id, title) VALUES (?, ?, '变量作用域与 LEGB 查找规则')",
                    courseA, chA5);
            long kpA5 = db.queryForObject("SELECT id FROM knowledge_point WHERE chapter_id = ?", Long.class, chA5);

            db.update("INSERT INTO chapter(course_id, title, sort_order) VALUES (?, '第1章 跨课章节', 1)", courseB);
            long chB1 = db.queryForObject("SELECT id FROM chapter WHERE course_id = ?", Long.class, courseB);

            db.update("INSERT INTO course_document(course_id, chapter_id) VALUES (?, NULL)", courseA);
            long docId = db.queryForObject("SELECT id FROM course_document WHERE course_id = ?", Long.class, courseA);
            String mdKey = "raw/" + UUID.randomUUID() + ".md";
            Files.createDirectories(storage.resolve(mdKey).getParent());
            Files.writeString(storage.resolve(mdKey), "# 第5章 函数与作用域\n\n## 5.3 变量作用域与 LEGB 查找规则\n\n内容",
                    StandardCharsets.UTF_8);

            db.update("""
                    INSERT INTO document_version(course_id, document_id, version_no, title, original_file_key,
                      source_format, markdown_file_key, source_note, license_note, local_demo_use,
                      student_preview_allowed, external_text_processing_allowed, external_image_processing_allowed,
                      review_status, index_status)
                    VALUES (?, ?, 1, '第5章 函数与作用域', ?, 'MD', ?, '原创', '授权', 1, 1, 1, 1, 'APPROVED', 'READY')
                    """, courseA, docId, mdKey, mdKey);
            long verId = db.queryForObject("SELECT id FROM document_version WHERE document_id = ?", Long.class, docId);
            db.update("UPDATE course_document SET current_version_id = ? WHERE id = ?", verId, docId);
            db.update("""
                    INSERT INTO knowledge_chunk(course_id, document_version_id, chapter_id, knowledge_point_id,
                      chunk_no, title, kind, content, pdf_page_from, pdf_page_to, review_status, is_enabled)
                    VALUES (?, ?, ?, ?, 1, '第5章 函数与作用域 / 5.3 变量作用域与 LEGB 查找规则', 'TEXT',
                            'global 与 nonlocal 区别说明。', 1, 1, 'APPROVED', 1)
                    """, courseA, verId, chA5, kpA5);
            long chunkId = db.queryForObject("SELECT id FROM knowledge_chunk WHERE document_version_id = ?", Long.class, verId);

            // 2. 学生调修改资料归属接口被 403 拒绝；跨课程章节被 404 拒绝
            mvc.perform(patch("/api/v1/admin/courses/" + courseA + "/documents/" + docId)
                            .session(student).header("X-CSRF-Token", csrf(student))
                            .contentType("application/json").content(json.writeValueAsBytes(Map.of("chapterId", chA5))))
                    .andExpect(status().isForbidden());
            mvc.perform(patch("/api/v1/admin/courses/" + courseA + "/documents/" + docId)
                            .session(admin).header("X-CSRF-Token", csrf(admin))
                            .contentType("application/json").content(json.writeValueAsBytes(Map.of("chapterId", chB1))))
                    .andExpect(status().isNotFound());

            // 3. 管理员将资料归属修改至 chA5 后再改回整门课程(null)，切片原 chapter_id 均不受影响且留存审计记录
            mvc.perform(patch("/api/v1/admin/courses/" + courseA + "/documents/" + docId)
                            .session(admin).header("X-CSRF-Token", csrf(admin))
                            .contentType("application/json").content(json.writeValueAsBytes(Map.of("chapterId", chA5))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.chapterId").value(Long.toString(chA5)))
                    .andExpect(jsonPath("$.data.chapterTitle").value("第5章 函数与作用域"));
            mvc.perform(patch("/api/v1/admin/courses/" + courseA + "/documents/" + docId)
                            .session(admin).header("X-CSRF-Token", csrf(admin))
                            .contentType("application/json").content("{\"chapterId\":null}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.chapterId").doesNotExist());

            Long chunkChapterAfter = db.queryForObject(
                    "SELECT chapter_id FROM knowledge_chunk WHERE id = ?", Long.class, chunkId);
            assertThat(chunkChapterAfter).isEqualTo(chA5);
            Integer auditCount = db.queryForObject(
                    "SELECT COUNT(*) FROM audit_event WHERE course_id = ? AND action = 'DOCUMENT_UPDATE_CHAPTER'",
                    Integer.class, courseA);
            assertThat(auditCount).isEqualTo(2);

            // 4. 内部证据回查应携带 sourceFormat="MD"
            var exec = executionRegistry.issue("CHAT", 1L, "STUDENT", courseA, null, null, null,
                    Set.of("evidence_resolution"), "rev-1", 60);
            try {
                mvc.perform(post("/internal/v1/executions/" + exec.executionId() + "/evidence-resolution")
                                .header("Authorization", "Bearer " + env.getProperty("app.internal-auth.inbound-token"))
                                .header(ExecutionRegistry.TOKEN_HEADER, exec.token())
                                .contentType("application/json")
                                .content(json.writeValueAsBytes(new RagData.EvidenceResolutionRequest(
                                        "rev-1", List.of(new RagData.CandidateRef(Long.toString(verId), Long.toString(chunkId)))))))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.evidence[0].sourceFormat").value("MD"));
            } finally {
                executionRegistry.revoke(exec.executionId());
            }

            // 5. 学生提问返回 Markdown 引用，验证 sourceFormat="MD" 与 sectionTitle 正确返回
            String convId = json.readTree(mvc.perform(post("/api/v1/me/courses/" + courseA + "/conversations")
                            .session(student).header("X-CSRF-Token", csrf(student)).header("Idempotency-Key", "sec-conv-1")
                            .contentType("application/json").content(json.writeValueAsBytes(Map.of("title", "MD引用验证"))))
                    .andExpect(status().isCreated()).andReturn().getResponse().getContentAsByteArray())
                    .at("/data/conversationId").asString();

            nextAgentDelayMs.set(0);
            nextAgentBody.set(json.writeValueAsString(Map.of("data", Map.of(
                    "executionId", "exec-md-1",
                    "intent", "course_qa",
                    "outcome", "ANSWERED",
                    "answer", "global 与 nonlocal 的区别见教材 [E1]。",
                    "evidenceRefs", List.of(Map.of("evidenceNo", "E1", "documentVersionId", Long.toString(verId), "chunkId", Long.toString(chunkId)))
            ))));
            mvc.perform(post("/api/v1/me/courses/" + courseA + "/conversations/" + convId + "/turns")
                            .session(student).header("X-CSRF-Token", csrf(student)).header("Idempotency-Key", "sec-turn-1")
                            .contentType("application/json").content(json.writeValueAsBytes(Map.of("text", "global 和 nonlocal 区别"))))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.data.assistantMessage.citations[0].sourceFormat").value("MD"))
                    .andExpect(jsonPath("$.data.assistantMessage.citations[0].previewType").value("MARKDOWN"))
                    .andExpect(jsonPath("$.data.assistantMessage.citations[0].sectionTitle")
                            .value("第5章 函数与作用域 / 5.3 变量作用域与 LEGB 查找规则"))
                    .andExpect(jsonPath("$.data.assistantMessage.citations[0].quoteText")
                            .value("global 与 nonlocal 区别说明。"));

            // 5.1 当资料版本被取消学生预览授权后，历史消息回查必须隐藏原文摘录，严防未授权文本泄漏
            db.update("UPDATE document_version SET student_preview_allowed = 0 WHERE id = ?", verId);
            var historyJson = json.readTree(mvc.perform(get("/api/v1/me/courses/" + courseA + "/conversations/" + convId + "/messages")
                            .session(student))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsByteArray());
            var hiddenCitation = historyJson.at("/data/items/1/citations/0");
            assertThat(hiddenCitation.get("canPreview").asBoolean()).isFalse();
            assertThat(hiddenCitation.path("quoteText").isNull() || hiddenCitation.path("quoteText").isMissingNode()).isTrue();
            db.update("UPDATE document_version SET student_preview_allowed = 1 WHERE id = ?", verId);

            // 6. 模拟上游读取超时，验证返回 504 AI_TIMEOUT 且不残留孤立提问；随后连续触发用户配额上限 429
            nextAgentDelayMs.set(850);
            mvc.perform(post("/api/v1/me/courses/" + courseA + "/conversations/" + convId + "/turns")
                            .session(student).header("X-CSRF-Token", csrf(student)).header("Idempotency-Key", "sec-turn-timeout")
                            .contentType("application/json").content(json.writeValueAsBytes(Map.of("text", "超时测试"))))
                    .andExpect(status().isGatewayTimeout())
                    .andExpect(jsonPath("$.code").value("AI_TIMEOUT"));

            nextAgentDelayMs.set(0);
            // 配额上限为 4（前两次已消耗 2 次，再发 2 次成功，第 5 次返回 429 AI_RATE_LIMITED）
            for (int i = 2; i <= 3; i++) {
                mvc.perform(post("/api/v1/me/courses/" + courseA + "/conversations/" + convId + "/turns")
                                .session(student).header("X-CSRF-Token", csrf(student)).header("Idempotency-Key", "sec-turn-" + i)
                                .contentType("application/json").content(json.writeValueAsBytes(Map.of("text", "第" + i + "次"))))
                        .andExpect(status().isCreated());
            }
            mvc.perform(post("/api/v1/me/courses/" + courseA + "/conversations/" + convId + "/turns")
                            .session(student).header("X-CSRF-Token", csrf(student)).header("Idempotency-Key", "sec-turn-429")
                            .contentType("application/json").content(json.writeValueAsBytes(Map.of("text", "超出配额"))))
                    .andExpect(status().isTooManyRequests())
                    .andExpect(header().exists("Retry-After"))
                    .andExpect(jsonPath("$.code").value("AI_RATE_LIMITED"));
        } finally {
            nextAgentDelayMs.set(0);
            nextStreamStallMs.set(0);
            loginRateLimiter.reset();
            aiTrafficGuard.resetQuotas();
            cleanupCourseData(courseA);
            cleanupCourseData(courseB);
            db.update("DELETE FROM app_user WHERE login_name LIKE 'sec-test-%'");
        }
    }

    /** 验证 SSE 在已收到响应头但正文停滞时能按空闲超时主动断流、输出 AI_TIMEOUT 并释放锁、提问与并发名额。 */
    @Test
    void sseBodyStallTimeoutCleansTurnLockAndReleasesConcurrencyPermit() throws Exception {
        loginRateLimiter.reset();
        aiTrafficGuard.resetQuotas();
        var student = signIn("STUDENT");
        long courseId = createPublishedCourse("SSE正文停滞超时测试");
        try {
            String convId = json.readTree(mvc.perform(post("/api/v1/me/courses/" + courseId + "/conversations")
                            .session(student).header("X-CSRF-Token", csrf(student)).header("Idempotency-Key", "sse-stall-conv")
                            .contentType("application/json").content(json.writeValueAsBytes(Map.of("title", "SSE超时"))))
                    .andExpect(status().isCreated()).andReturn().getResponse().getContentAsByteArray())
                    .at("/data/conversationId").asString();

            nextStreamStallMs.set(1200);
            var asyncMvc = mvc.perform(post("/api/v1/me/courses/" + courseId + "/conversations/" + convId + "/turns/stream")
                            .session(student).header("X-CSRF-Token", csrf(student)).header("Idempotency-Key", "sse-stall-turn")
                            .contentType("application/json").content(json.writeValueAsBytes(Map.of("text", "正文停滞测试"))))
                    .andExpect(request().asyncStarted())
                    .andReturn();
            String sseText = mvc.perform(asyncDispatch(asyncMvc))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

            assertThat(sseText).contains("event: status");
            assertThat(sseText).contains("event: error");
            assertThat(sseText).contains("\"code\":\"AI_TIMEOUT\"");

            Integer msgCount = db.queryForObject(
                    "SELECT COUNT(*) FROM chat_message WHERE conversation_id = ?", Integer.class, Long.parseLong(convId));
            String activeTurn = db.queryForObject(
                    "SELECT active_turn_id FROM chat_conversation WHERE id = ?", String.class, Long.parseLong(convId));
            assertThat(msgCount).isZero();
            assertThat(activeTurn).isNull();

            // 全局并发上限为 2，确认停滞超时后并发名额已完全归还
            try (var p1 = aiTrafficGuard.acquire(801L); var p2 = aiTrafficGuard.acquire(802L)) {
                assertThat(p1).isNotNull();
                assertThat(p2).isNotNull();
            }
        } finally {
            nextStreamStallMs.set(0);
            aiTrafficGuard.resetQuotas();
            cleanupCourseData(courseId);
            db.update("DELETE FROM app_user WHERE login_name LIKE 'sec-test-%'");
        }
    }

    /** 验证 SSE 异步任务在正文回调未运行前即被取消或超时时，生命周期拦截器仍幂等清理提问、会话锁与并发许可。 */
    @Test
    void sseLifecycleCleanupRunsEvenWhenStreamBodyNeverExecutes() throws Exception {
        loginRateLimiter.reset();
        aiTrafficGuard.resetQuotas();
        var student = signIn("STUDENT");
        long studentId = db.queryForObject(
                "SELECT id FROM app_user WHERE login_name LIKE 'sec-test-%' ORDER BY id DESC LIMIT 1", Long.class);
        long courseId = createPublishedCourse("SSE生命周期清理测试");
        try {
            String convIdStr = json.readTree(mvc.perform(post("/api/v1/me/courses/" + courseId + "/conversations")
                            .session(student).header("X-CSRF-Token", csrf(student)).header("Idempotency-Key", "sse-abort-conv")
                            .contentType("application/json").content(json.writeValueAsBytes(Map.of("title", "生命周期"))))
                    .andExpect(status().isCreated()).andReturn().getResponse().getContentAsByteArray())
                    .at("/data/conversationId").asString();
            long convId = Long.parseLong(convIdStr);

            ChatService.PreparedStream prepared = chatService.prepareTurnStream(
                    studentId,
                    courseId,
                    convId,
                    new ChatData.TurnRequest("未执行取消测试", null, null, null, null),
                    "sse-never-ran-1",
                    "req-sse-abort"
            );

            // 回调未执行前：消息已预写入、会话已锁定且已占用 1 个并发名额（总共 2 个名额）
            assertThat(db.queryForObject(
                    "SELECT COUNT(*) FROM chat_message WHERE conversation_id = ?", Integer.class, convId)).isEqualTo(1);
            assertThat(db.queryForObject(
                    "SELECT active_turn_id FROM chat_conversation WHERE id = ?", String.class, convId)).isNotNull();
            try (var second = aiTrafficGuard.acquire(901L)) {
                assertThat(second).isNotNull();
                assertThatThrownBy(() -> aiTrafficGuard.acquire(902L)).isInstanceOf(AiRateLimitException.class);
            }

            // 模拟线程池拒绝/请求取消，未调用 prepared.body() 直接触发生命周期结束回调
            var webReq = new ServletWebRequest(new MockHttpServletRequest());
            prepared.lifecycleInterceptor().handleTimeout(webReq, () -> null);
            prepared.lifecycleInterceptor().afterCompletion(webReq, () -> null);

            assertThat(db.queryForObject(
                    "SELECT COUNT(*) FROM chat_message WHERE conversation_id = ?", Integer.class, convId)).isZero();
            assertThat(db.queryForObject(
                    "SELECT active_turn_id FROM chat_conversation WHERE id = ?", String.class, convId)).isNull();
            try (var p1 = aiTrafficGuard.acquire(901L); var p2 = aiTrafficGuard.acquire(902L)) {
                assertThat(p1).isNotNull();
                assertThat(p2).isNotNull();
            }
        } finally {
            aiTrafficGuard.resetQuotas();
            cleanupCourseData(courseId);
            db.update("DELETE FROM app_user WHERE login_name LIKE 'sec-test-%'");
        }
    }

    /** 创建并登录测试账号。 */
    private MockHttpSession signIn(String role) throws Exception {
        String name = "sec-test-" + UUID.randomUUID();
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

    /** 获取会话 CSRF 令牌。 */
    private String csrf(MockHttpSession session) throws Exception {
        return json.readTree(mvc.perform(get("/api/v1/auth/csrf").session(session))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray())
                .at("/data/csrfToken").asString();
    }

    /** 创建已发布课程并返回 ID。 */
    private long createPublishedCourse(String title) {
        String code = "sec-" + UUID.randomUUID();
        db.update("INSERT INTO course(course_code, title, status) VALUES (?, ?, 'PUBLISHED')", code, title);
        return db.queryForObject("SELECT id FROM course WHERE course_code = ?", Long.class, code);
    }

    /** 清理隔离测试课程及其子表记录。 */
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

    /** 仅供单元测试推进时间窗口的可变 UTC 时钟。 */
    private static final class MutableClock extends Clock {
        private Instant current;

        private MutableClock(Instant initial) {
            this.current = initial;
        }

        void advanceSeconds(long seconds) {
            this.current = this.current.plusSeconds(seconds);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}

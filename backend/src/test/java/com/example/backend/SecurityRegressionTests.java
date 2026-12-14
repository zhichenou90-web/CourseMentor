package com.example.backend;

import com.example.backend.config.AppProperties;
import com.example.backend.module.plan.PlanData;
import com.example.backend.module.plan.PlanDraftSigner;
import com.example.backend.module.rag.ExecutionRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 集中回归 SEC-01~SEC-03 权限边界、伪造身份防御、内部工具最小权限与 SYS-10 同课双草案并发确认。 */
@SpringBootTest(properties = "app.document-jobs.enabled=false")
@AutoConfigureMockMvc
class SecurityRegressionTests {

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    @Autowired PasswordEncoder passwords;
    @Autowired AppProperties app;
    @Autowired ExecutionRegistry registry;
    @Autowired PlanDraftSigner signer;

    /** 验证未认证拦截、缺失 CSRF 拒绝、学生越权管理端、伪造身份头无效与内部接口工具最小权限。 */
    @Test
    void securityBoundariesAndConcurrentPlanConfirm() throws Exception {
        var studentA = signIn("STUDENT");
        var studentB = signIn("STUDENT");
        long courseId = createPublishedCourse("安全回归测试课程");
        try {
            long kpId = seedPoint(courseId, "第一章", "安全测试知识点");

            // SEC-01：无会话访问受保护学生与管理接口一律返回 401 AUTH_REQUIRED
            mvc.perform(get("/api/v1/me/learning-courses"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value("AUTH_REQUIRED"));
            mvc.perform(get("/api/v1/admin/courses/" + courseId + "/questions"))
                    .andExpect(status().isUnauthorized());

            // SEC-01：已登录但缺失或错误 CSRF 令牌的状态变更必须返回 403 CSRF_REJECTED
            mvc.perform(post("/api/v1/me/courses/" + courseId + "/conversations")
                            .session(studentA).header("Idempotency-Key", "no-csrf")
                            .contentType("application/json").content("{}"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("CSRF_REJECTED"));

            // SEC-02：学生调用管理员接口全部返回 403 ROLE_FORBIDDEN
            mvc.perform(post("/api/v1/admin/courses/" + courseId + "/retrieval-tests")
                            .session(studentA).header("X-CSRF-Token", csrf(studentA))
                            .contentType("application/json").content(json.writeValueAsBytes(Map.of("query", "测试"))))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("ROLE_FORBIDDEN"));

            // SEC-02：客户端携带伪造 X-User-Id / userId 查询仍只能看到当前登录学生本人数据
            long studentAId = currentUserId(studentA);
            long studentBId = currentUserId(studentB);
            mvc.perform(post("/api/v1/me/courses/" + courseId + "/conversations")
                            .session(studentA).header("X-CSRF-Token", csrf(studentA))
                            .header("Idempotency-Key", "sec-conv-a")
                            .contentType("application/json").content(json.writeValueAsBytes(Map.of("title", "A的私密会话"))))
                    .andExpect(status().isCreated());
            mvc.perform(get("/api/v1/me/courses/" + courseId + "/conversations")
                            .session(studentB)
                            .header("X-User-Id", Long.toString(studentAId))
                            .param("userId", Long.toString(studentAId)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.total").value(0));

            // SEC-03：仅携带浏览器会话访问 /internal/v1 返回 401；反向服务凭据返回 401；工具越权返回 403 TOOL_NOT_ALLOWED
            var limitedExec = registry.issue("RETRIEVAL_TEST", studentAId, "STUDENT", courseId,
                    null, null, Set.of("retrieval_scope"), "rev-sec", 60);
            try {
                String base = "/internal/v1/executions/" + limitedExec.executionId();
                mvc.perform(get(base + "/learning-statistics").session(studentA))
                        .andExpect(status().isUnauthorized());
                mvc.perform(get(base + "/learning-statistics")
                                .header("Authorization", "Bearer " + app.getAi().getOutboundToken())
                                .header(ExecutionRegistry.TOKEN_HEADER, limitedExec.token()))
                        .andExpect(status().isForbidden())
                        .andExpect(jsonPath("$.code").value("INTERNAL_AUTH_FORBIDDEN"));
                mvc.perform(get(base + "/learning-statistics")
                                .header("Authorization", "Bearer " + app.getInternalAuth().getInboundToken())
                                .header(ExecutionRegistry.TOKEN_HEADER, limitedExec.token()))
                        .andExpect(status().isForbidden())
                        .andExpect(jsonPath("$.code").value("TOOL_NOT_ALLOWED"));
                mvc.perform(get(base + "/plan-summary")
                                .header("Authorization", "Bearer " + app.getInternalAuth().getInboundToken())
                                .header(ExecutionRegistry.TOKEN_HEADER, limitedExec.token()))
                        .andExpect(status().isForbidden())
                        .andExpect(jsonPath("$.code").value("TOOL_NOT_ALLOWED"));
            } finally {
                registry.revoke(limitedExec.executionId());
            }

            // SYS-10：同一学生在同一课程下对两份合法草案同时并发确认，必须精确 1 份成功 201、1 份冲突 409 ACTIVE_PLAN_EXISTS
            LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
            LocalDate end = today.plusDays(3);
            var draft1 = new PlanData.PlanDraft("并发草案一", today, end,
                    new PlanData.DraftBasis("COURSE_OUTLINE", null, null, 0, "测试"),
                    List.of(new PlanData.DraftTask("任务一", today, 30, Long.toString(kpId), "安全测试知识点")));
            var draft2 = new PlanData.PlanDraft("并发草案二", today, end,
                    new PlanData.DraftBasis("COURSE_OUTLINE", null, null, 0, "测试"),
                    List.of(new PlanData.DraftTask("任务二", end, 35, Long.toString(kpId), "安全测试知识点")));
            String key1 = "conc-plan-1-" + UUID.randomUUID();
            String key2 = "conc-plan-2-" + UUID.randomUUID();
            String tok1 = signer.sign(studentBId, courseId, draft1, key1).token();
            String tok2 = signer.sign(studentBId, courseId, draft2, key2).token();
            String csrfToken = csrf(studentB);

            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<Integer> f1 = pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return mvc.perform(post("/api/v1/me/courses/" + courseId + "/plans")
                                    .session(studentB).header("X-CSRF-Token", csrfToken).header("Idempotency-Key", key1)
                                    .contentType("application/json")
                                    .content(json.writeValueAsBytes(Map.of("draft", draft1, "draftToken", tok1))))
                            .andReturn().getResponse().getStatus();
                });
                Future<Integer> f2 = pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return mvc.perform(post("/api/v1/me/courses/" + courseId + "/plans")
                                    .session(studentB).header("X-CSRF-Token", csrfToken).header("Idempotency-Key", key2)
                                    .contentType("application/json")
                                    .content(json.writeValueAsBytes(Map.of("draft", draft2, "draftToken", tok2))))
                            .andReturn().getResponse().getStatus();
                });
                ready.await();
                go.countDown();
                List<Integer> statuses = List.of(f1.get(), f2.get()).stream().sorted().toList();
                assertThat(statuses).containsExactly(201, 409);
            } finally {
                pool.shutdownNow();
            }
            Long savedPlans = db.queryForObject(
                    "SELECT COUNT(*) FROM learning_plan WHERE student_id = ? AND course_id = ?",
                    Long.class, studentBId, courseId);
            assertThat(savedPlans).isEqualTo(1L);

            // 7. 草稿课程防探测回归：学生访问 DRAFT 课程的历史/统计/错题/会话/计划接口必须统一返回 404
            String draftCode = "sec-draft-" + UUID.randomUUID();
            db.update("INSERT INTO course(course_code, title, status) VALUES (?, '草稿隔离测试课', 'DRAFT')", draftCode);
            long draftCourseId = db.queryForObject("SELECT id FROM course WHERE course_code = ?", Long.class, draftCode);
            try {
                mvc.perform(get("/api/v1/me/courses/" + draftCourseId + "/conversations").session(studentA))
                        .andExpect(status().isNotFound());
                mvc.perform(get("/api/v1/me/courses/" + draftCourseId + "/plans").session(studentA))
                        .andExpect(status().isNotFound());
                mvc.perform(get("/api/v1/me/courses/" + draftCourseId + "/statistics").session(studentA))
                        .andExpect(status().isNotFound());
                mvc.perform(get("/api/v1/me/courses/" + draftCourseId + "/wrong-questions").session(studentA))
                        .andExpect(status().isNotFound());
                mvc.perform(get("/api/v1/me/courses/" + draftCourseId + "/answer-attempts").session(studentA))
                        .andExpect(status().isNotFound());
            } finally {
                cleanupCourse(draftCourseId);
            }
        } finally {
            cleanupCourse(courseId);
            db.update("DELETE FROM app_user WHERE login_name LIKE 'sec-test-%'");
        }
    }

    /** 创建已发布测试课程。 */
    private long createPublishedCourse(String title) {
        String code = "sec-" + UUID.randomUUID();
        db.update("INSERT INTO course(course_code, title, status) VALUES (?, ?, 'PUBLISHED')", code, title);
        return db.queryForObject("SELECT id FROM course WHERE course_code = ?", Long.class, code);
    }

    /** 在课程下创建一个启用章节与启用知识点。 */
    private long seedPoint(long courseId, String chTitle, String kpTitle) {
        db.update("INSERT INTO chapter(course_id, title) VALUES (?, ?)", courseId, chTitle);
        long chId = db.queryForObject("SELECT id FROM chapter WHERE course_id = ?", Long.class, courseId);
        db.update("INSERT INTO knowledge_point(course_id, chapter_id, title) VALUES (?, ?, ?)", courseId, chId, kpTitle);
        return db.queryForObject("SELECT id FROM knowledge_point WHERE chapter_id = ?", Long.class, chId);
    }

    /** 清理本测试创建的隔离课程数据。 */
    private void cleanupCourse(long courseId) {
        db.update("DELETE FROM chat_message_citation WHERE course_id = ?", courseId);
        db.update("DELETE FROM chat_summary WHERE course_id = ?", courseId);
        db.update("DELETE FROM chat_message WHERE course_id = ?", courseId);
        db.update("DELETE FROM chat_conversation WHERE course_id = ?", courseId);
        db.update("DELETE FROM learning_plan_task WHERE course_id = ?", courseId);
        db.update("DELETE FROM learning_plan WHERE course_id = ?", courseId);
        db.update("DELETE FROM audit_event WHERE course_id = ?", courseId);
        db.update("DELETE FROM operation_request WHERE scope_key LIKE ?", "course:" + courseId + ":%");
        db.update("DELETE FROM knowledge_point WHERE course_id = ?", courseId);
        db.update("DELETE FROM chapter WHERE course_id = ?", courseId);
        db.update("DELETE FROM course WHERE id = ?", courseId);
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

    /** 从 /api/v1/auth/me 读取当前会话对应的可信用户主键。 */
    private long currentUserId(MockHttpSession session) throws Exception {
        return Long.parseLong(json.readTree(mvc.perform(get("/api/v1/auth/me").session(session))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray())
                .at("/data/userId").asString());
    }

    /** 读取模拟会话的 CSRF 令牌。 */
    private String csrf(MockHttpSession session) throws Exception {
        return json.readTree(mvc.perform(get("/api/v1/auth/csrf").session(session))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray())
                .at("/data/csrfToken").asString();
    }
}

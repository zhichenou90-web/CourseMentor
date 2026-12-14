package com.example.backend;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 验证 M5 个性化学习计划草案签名、独立确认保存、单课唯一有效计划、任务联动完成、到期释放及下架只读。 */
@SpringBootTest(properties = "app.document-jobs.enabled=false")
@AutoConfigureMockMvc
class LearningPlanTests {
    private static HttpServer mockAi;
    private static final AtomicReference<String> nextPlanResponse = new AtomicReference<>();

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    @Autowired PasswordEncoder passwords;

    /** 启动本地模拟 AI 服务响应 PLAN_DRAFT 执行请求。 */
    @BeforeAll
    static void startMockAi() throws Exception {
        mockAi = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockAi.createContext("/internal/v1/agent/executions", exchange -> {
            byte[] body = nextPlanResponse.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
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

    /** 将测试环境中的 AI 服务地址指向本地模拟端口。 */
    @DynamicPropertySource
    static void configureProps(DynamicPropertyRegistry registry) {
        registry.add("app.ai.base-url", () -> "http://127.0.0.1:" + mockAi.getAddress().getPort());
    }

    /** 端到端验证草案预览不落库、签名防篡改、唯一有效计划冲突、完成与到期释放名额、操作核对与跨生隔离。 */
    @Test
    void fullPlanDraftSignatureConfirmUniqueSlotAndLifecycle() throws Exception {
        var studentA = signIn("STUDENT");
        var studentB = signIn("STUDENT");
        long courseA = createPublishedCourse("数据结构-计划测试");
        long courseB = createPublishedCourse("操作系统-计划测试");
        try {
            long kpA = seedPoint(courseA, "线性表", "单链表");
            long kpB = seedPoint(courseB, "进程管理", "进程调度");
            LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
            LocalDate end = today.plusDays(4);

            // 1. 生成计划草案（仅返回签名预览，数据库绝不写入正式计划）
            nextPlanResponse.set(buildMockDraftResponse("第一份单链表巩固计划", today, end, kpA));
            var draft1 = json.readTree(mvc.perform(post("/api/v1/me/courses/" + courseA + "/plan-drafts")
                            .session(studentA).header("X-CSRF-Token", csrf(studentA)).header("Idempotency-Key", "pd-1")
                            .contentType("application/json")
                            .content(json.writeValueAsBytes(Map.of("focus", "单链表", "startDate", today.toString(), "endDate", end.toString()))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.draftToken").isNotEmpty())
                    .andExpect(jsonPath("$.data.hasActivePlan").value(false))
                    .andReturn().getResponse().getContentAsByteArray()).at("/data");

            Long planCountBeforeConfirm = db.queryForObject(
                    "SELECT COUNT(*) FROM learning_plan WHERE course_id = ?", Long.class, courseA);
            assertThat(planCountBeforeConfirm).isEqualTo(0L);

            String token1 = draft1.at("/draftToken").asString();
            String confirmKey1 = draft1.at("/confirmationKey").asString();
            JsonNode draftObj1 = draft1.at("/draft");

            // 2. 篡改草案标题或跨账号使用他人凭据必须返回 422 DRAFT_INVALID
            Map<String, Object> tampered = json.treeToValue(draftObj1, Map.class);
            tampered.put("title", "被客户端篡改的标题");
            mvc.perform(post("/api/v1/me/courses/" + courseA + "/plans")
                            .session(studentA).header("X-CSRF-Token", csrf(studentA)).header("Idempotency-Key", confirmKey1)
                            .contentType("application/json")
                            .content(json.writeValueAsBytes(Map.of("draft", tampered, "draftToken", token1))))
                    .andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.code").value("DRAFT_INVALID"));

            mvc.perform(post("/api/v1/me/courses/" + courseA + "/plans")
                            .session(studentB).header("X-CSRF-Token", csrf(studentB)).header("Idempotency-Key", confirmKey1)
                            .contentType("application/json")
                            .content(json.writeValueAsBytes(Map.of("draft", draftObj1, "draftToken", token1))))
                    .andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.code").value("DRAFT_INVALID"));

            // 3. 学生 A 正常独立确认保存计划，且同键重放幂等返回同一 planId
            var saved1 = json.readTree(mvc.perform(post("/api/v1/me/courses/" + courseA + "/plans")
                            .session(studentA).header("X-CSRF-Token", csrf(studentA)).header("Idempotency-Key", confirmKey1)
                            .contentType("application/json")
                            .content(json.writeValueAsBytes(Map.of("draft", draftObj1, "draftToken", token1))))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.data.status").value("ACTIVE"))
                    .andExpect(jsonPath("$.data.tasks.length()").value(2))
                    .andReturn().getResponse().getContentAsByteArray()).at("/data");
            String plan1Id = saved1.at("/planId").asString();
            String task1Id = saved1.at("/tasks/0/taskId").asString();
            String task2Id = saved1.at("/tasks/1/taskId").asString();

            // 同键重复确认原样回放
            mvc.perform(post("/api/v1/me/courses/" + courseA + "/plans")
                            .session(studentA).header("X-CSRF-Token", csrf(studentA)).header("Idempotency-Key", confirmKey1)
                            .contentType("application/json")
                            .content(json.writeValueAsBytes(Map.of("draft", draftObj1, "draftToken", token1))))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.data.planId").value(plan1Id));

            // 通过操作回执查询确认真实写入状态
            mvc.perform(get("/api/v1/me/courses/" + courseA + "/operations")
                            .param("type", "PLAN_CONFIRM").param("key", confirmKey1).session(studentA))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.state").value("SUCCEEDED"))
                    .andExpect(jsonPath("$.data.resultResourceId").value(plan1Id));

            // 学生 B 不可查看学生 A 的计划
            mvc.perform(get("/api/v1/me/courses/" + courseA + "/plans/" + plan1Id).session(studentB))
                    .andExpect(status().isNotFound());

            // 4. 已有有效计划时：仍可预览新草案，但保存必须返回 409 ACTIVE_PLAN_EXISTS + activePlanId
            nextPlanResponse.set(buildMockDraftResponse("第二份新计划", today, end, kpA));
            var draft2 = json.readTree(mvc.perform(post("/api/v1/me/courses/" + courseA + "/plan-drafts")
                            .session(studentA).header("X-CSRF-Token", csrf(studentA)).header("Idempotency-Key", "pd-2")
                            .contentType("application/json")
                            .content(json.writeValueAsBytes(Map.of("focus", "复习强化"))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.hasActivePlan").value(true))
                    .andExpect(jsonPath("$.data.activePlanId").value(plan1Id))
                    .andReturn().getResponse().getContentAsByteArray()).at("/data");

            mvc.perform(post("/api/v1/me/courses/" + courseA + "/plans")
                            .session(studentA).header("X-CSRF-Token", csrf(studentA))
                            .header("Idempotency-Key", draft2.at("/confirmationKey").asString())
                            .contentType("application/json")
                            .content(json.writeValueAsBytes(Map.of("draft", draft2.at("/draft"), "draftToken", draft2.at("/draftToken").asString()))))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("ACTIVE_PLAN_EXISTS"))
                    .andExpect(jsonPath("$.activePlanId").value(plan1Id));

            // 另一门课程（courseB）独立拥有名额，可正常保存计划
            nextPlanResponse.set(buildMockDraftResponse("操作系统复习计划", today, end, kpB));
            var draftB = json.readTree(mvc.perform(post("/api/v1/me/courses/" + courseB + "/plan-drafts")
                            .session(studentA).header("X-CSRF-Token", csrf(studentA)).header("Idempotency-Key", "pd-b1")
                            .contentType("application/json").content(json.writeValueAsBytes(Map.of("focus", "进程调度"))))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray()).at("/data");
            mvc.perform(post("/api/v1/me/courses/" + courseB + "/plans")
                            .session(studentA).header("X-CSRF-Token", csrf(studentA))
                            .header("Idempotency-Key", draftB.at("/confirmationKey").asString())
                            .contentType("application/json")
                            .content(json.writeValueAsBytes(Map.of("draft", draftB.at("/draft"), "draftToken", draftB.at("/draftToken").asString()))))
                    .andExpect(status().isCreated());

            // 5. 逐项完成 plan1 的两个任务：第 1 项后仍 ACTIVE，最后一项后自动置 COMPLETED 并释放名额
            mvc.perform(patch("/api/v1/me/courses/" + courseA + "/plans/" + plan1Id + "/tasks/" + task1Id)
                            .session(studentA).header("X-CSRF-Token", csrf(studentA)).header("Idempotency-Key", "tk-1")
                            .contentType("application/json").content(json.writeValueAsBytes(Map.of("status", "COMPLETED"))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.planStatus").value("ACTIVE"))
                    .andExpect(jsonPath("$.data.completedTasks").value(1));
            mvc.perform(patch("/api/v1/me/courses/" + courseA + "/plans/" + plan1Id + "/tasks/" + task2Id)
                            .session(studentA).header("X-CSRF-Token", csrf(studentA)).header("Idempotency-Key", "tk-2")
                            .contentType("application/json").content(json.writeValueAsBytes(Map.of("status", "COMPLETED"))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.planStatus").value("COMPLETED"))
                    .andExpect(jsonPath("$.data.completedTasks").value(2));

            // 原计划已完成，之前被冲突拒绝的 draft2 凭据尚有效，现在可以顺利确认保存！
            var saved2 = json.readTree(mvc.perform(post("/api/v1/me/courses/" + courseA + "/plans")
                            .session(studentA).header("X-CSRF-Token", csrf(studentA))
                            .header("Idempotency-Key", draft2.at("/confirmationKey").asString())
                            .contentType("application/json")
                            .content(json.writeValueAsBytes(Map.of("draft", draft2.at("/draft"), "draftToken", draft2.at("/draftToken").asString()))))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.data.status").value("ACTIVE"))
                    .andReturn().getResponse().getContentAsByteArray()).at("/data");
            String plan2Id = saved2.at("/planId").asString();

            // 6. 模拟 plan2 超过结束日，自动转为 EXPIRED 并释放名额，同时历史计划保留共 2 份
            db.update("UPDATE learning_plan SET start_date = ?, end_date = ? WHERE id = ?",
                    Date.valueOf(today.minusDays(5)), Date.valueOf(today.minusDays(1)), Long.parseLong(plan2Id));
            mvc.perform(get("/api/v1/me/courses/" + courseA + "/plans/" + plan2Id).session(studentA))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.status").value("EXPIRED"));
            mvc.perform(get("/api/v1/me/courses/" + courseA + "/plans").session(studentA))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.total").value(2));

            // 7. 验证过去结束日期在生成草案阶段被拦截返回 422 VALIDATION_FAILED
            mvc.perform(post("/api/v1/me/courses/" + courseA + "/plan-drafts")
                            .session(studentA).header("X-CSRF-Token", csrf(studentA)).header("Idempotency-Key", "pd-past-end")
                            .contentType("application/json")
                            .content(json.writeValueAsBytes(Map.of(
                                    "focus", "复习",
                                    "startDate", today.minusDays(5).toString(),
                                    "endDate", today.minusDays(1).toString()))))
                    .andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

            // 8. 课程下架后：关闭新草案生成（409 COURSE_UNAVAILABLE），本人历史计划保持只读可见
            db.update("UPDATE course SET status = 'UNPUBLISHED' WHERE id = ?", courseA);
            mvc.perform(post("/api/v1/me/courses/" + courseA + "/plan-drafts")
                            .session(studentA).header("X-CSRF-Token", csrf(studentA)).header("Idempotency-Key", "pd-after-unpub")
                            .contentType("application/json").content(json.writeValueAsBytes(Map.of("focus", "复习"))))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("COURSE_UNAVAILABLE"));
            mvc.perform(get("/api/v1/me/courses/" + courseA + "/plans/" + plan1Id).session(studentA))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.readOnly").value(true));
        } finally {
            cleanupCourse(courseA);
            cleanupCourse(courseB);
            db.update("DELETE FROM app_user WHERE login_name LIKE 'plan-test-%'");
        }
    }

    /** 构造模拟 FastAPI 返回的结构化学习计划草案 JSON。 */
    private String buildMockDraftResponse(String title, LocalDate start, LocalDate end, long kpId) {
        return json.writeValueAsString(Map.of("data", Map.of(
                "executionId", "exec-plan-mock",
                "intent", "plan_draft",
                "outcome", "ANSWERED",
                "answer", "已生成计划草案",
                "planDraft", Map.of(
                        "title", title,
                        "startDate", start.toString(),
                        "endDate", end.toString(),
                        "basis", Map.of("type", "COURSE_OUTLINE", "validAttempts", 0, "note", "依据课程目录"),
                        "tasks", List.of(
                                Map.of("title", "复习核心概念并整理笔记", "scheduledDate", start.toString(),
                                        "estimatedMinutes", 30, "knowledgePointId", Long.toString(kpId)),
                                Map.of("title", "完成章节正式练习并复盘错题", "scheduledDate", end.toString(),
                                        "estimatedMinutes", 40, "knowledgePointId", Long.toString(kpId))
                        )
                )
        )));
    }

    /** 创建已发布测试课程。 */
    private long createPublishedCourse(String title) {
        String code = "plan-" + UUID.randomUUID();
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

    /** 清理本测试创建的隔离课程与计划数据。 */
    private void cleanupCourse(long courseId) {
        db.update("DELETE FROM learning_plan_task WHERE course_id = ?", courseId);
        db.update("DELETE FROM learning_plan WHERE course_id = ?", courseId);
        db.update("DELETE FROM audit_event WHERE course_id = ?", courseId);
        db.update("DELETE FROM operation_request WHERE scope_key LIKE ?", "course:" + courseId + ":%");
        db.update("DELETE FROM knowledge_point WHERE course_id = ?", courseId);
        db.update("DELETE FROM chapter WHERE course_id = ?", courseId);
        db.update("DELETE FROM course WHERE id = ?", courseId);
    }

    /** 创建并登录指定角色的隔离测试账号。 */
    private MockHttpSession signIn(String role) throws Exception {
        String name = "plan-test-" + UUID.randomUUID();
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

    /** 读取模拟会话的 CSRF 令牌。 */
    private String csrf(MockHttpSession session) throws Exception {
        return json.readTree(mvc.perform(get("/api/v1/auth/csrf").session(session))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray())
                .at("/data/csrfToken").asString();
    }
}

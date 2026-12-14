package com.example.backend;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 验证学生课程收藏幂等性、发布状态校验、简介/编码检索、跨账号隔离及取消收藏对历史学习记录的非破坏性。
 */
@SpringBootTest(properties = "app.document-jobs.enabled=false")
@AutoConfigureMockMvc
class CourseBookmarkTests {

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    @Autowired PasswordEncoder passwords;

    /** 验证收藏已发布课程、按名称/简介/编码筛选、下架/草稿拦截、取消收藏及跨学生隔离。 */
    @Test
    void bookmarkLifecycleAndSearchFiltersWorkWithCrossStudentIsolation() throws Exception {
        var studentA = signIn("STUDENT");
        var studentB = signIn("STUDENT");
        long studentAId = findLatestTestUserId();

        String pubCode1 = "bk-py-" + UUID.randomUUID().toString().substring(0, 8);
        String pubCode2 = "bk-alg-" + UUID.randomUUID().toString().substring(0, 8);
        String draftCode = "bk-draft-" + UUID.randomUUID().toString().substring(0, 8);
        String unpubCode = "bk-off-" + UUID.randomUUID().toString().substring(0, 8);

        long pubCourse1 = createCourse(pubCode1, "Python 工程化导论", "涵盖虚拟环境与异步编程实战", "PUBLISHED");
        long pubCourse2 = createCourse(pubCode2, "图论与最短路径", "Dijkstra 与 Floyd 算法专题", "PUBLISHED");
        long draftCourse = createCourse(draftCode, "草稿课程", "不应允许收藏", "DRAFT");
        long unpubCourse = createCourse(unpubCode, "已下架课程", "历史归档", "UNPUBLISHED");

        try {
            db.update("INSERT INTO chapter(course_id, title, sort_order) VALUES (?, '第1章', 1)", pubCourse1);
            db.update("INSERT INTO chapter(course_id, title, sort_order) VALUES (?, '第2章', 2)", pubCourse1);

            // 1. 收藏草稿课程返回 404，已下架课程返回 409 COURSE_UNAVAILABLE
            mvc.perform(put("/api/v1/me/courses/" + draftCourse + "/bookmark")
                            .session(studentA).header("X-CSRF-Token", csrf(studentA)))
                    .andExpect(status().isNotFound());
            mvc.perform(put("/api/v1/me/courses/" + unpubCourse + "/bookmark")
                            .session(studentA).header("X-CSRF-Token", csrf(studentA)))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("COURSE_UNAVAILABLE"));

            // 2. 幂等收藏 pubCourse1 与 pubCourse2，纯收藏（无答题/无会话）即可进入 /me/learning-courses 且带 chapterCount
            mvc.perform(put("/api/v1/me/courses/" + pubCourse1 + "/bookmark")
                            .session(studentA).header("X-CSRF-Token", csrf(studentA)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.courseId").value(Long.toString(pubCourse1)))
                    .andExpect(jsonPath("$.data.bookmarked").value(true));
            mvc.perform(put("/api/v1/me/courses/" + pubCourse1 + "/bookmark")
                            .session(studentA).header("X-CSRF-Token", csrf(studentA)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.bookmarked").value(true));
            mvc.perform(put("/api/v1/me/courses/" + pubCourse2 + "/bookmark")
                            .session(studentA).header("X-CSRF-Token", csrf(studentA)))
                    .andExpect(status().isOk());

            mvc.perform(get("/api/v1/me/learning-courses").session(studentA))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.total").value(2))
                    .andExpect(jsonPath("$.data.items[?(@.courseId == '" + pubCourse1 + "')].bookmarked").value(true))
                    .andExpect(jsonPath("$.data.items[?(@.courseId == '" + pubCourse1 + "')].chapterCount").value(2));

            // 3. 课程广场与我的课程均支持按简介和课程标识检索
            mvc.perform(get("/api/v1/courses").param("keyword", "异步编程").session(studentA))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.items[?(@.courseId == '" + pubCourse1 + "')]").exists());
            mvc.perform(get("/api/v1/me/learning-courses").param("keyword", pubCode2).session(studentA))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.total").value(1))
                    .andExpect(jsonPath("$.data.items[0].courseId").value(Long.toString(pubCourse2)));

            // 4. 跨学生隔离：学生 B 看不到学生 A 的收藏，且学生 B 调用取消收藏不影响学生 A
            mvc.perform(get("/api/v1/me/learning-courses").session(studentB))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.total").value(0));
            mvc.perform(delete("/api/v1/me/courses/" + pubCourse1 + "/bookmark")
                            .session(studentB).header("X-CSRF-Token", csrf(studentB)))
                    .andExpect(status().isNoContent());

            mvc.perform(get("/api/v1/me/learning-courses").session(studentA))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.total").value(2));

            // 5. 为 pubCourse2 创建一条会话记录后再取消全部收藏：纯收藏课 pubCourse1 移出列表，有对话记录的 pubCourse2 保留且 bookmarked=false
            mvc.perform(post("/api/v1/me/courses/" + pubCourse2 + "/conversations")
                            .session(studentA).header("X-CSRF-Token", csrf(studentA))
                            .header("Idempotency-Key", "bk-conv-" + UUID.randomUUID())
                            .contentType("application/json").content("{\"title\":\"学习对话\"}"))
                    .andExpect(status().isCreated());

            mvc.perform(delete("/api/v1/me/courses/" + pubCourse1 + "/bookmark")
                            .session(studentA).header("X-CSRF-Token", csrf(studentA)))
                    .andExpect(status().isNoContent());
            mvc.perform(delete("/api/v1/me/courses/" + pubCourse2 + "/bookmark")
                            .session(studentA).header("X-CSRF-Token", csrf(studentA)))
                    .andExpect(status().isNoContent());

            mvc.perform(get("/api/v1/me/learning-courses").session(studentA))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.total").value(1))
                    .andExpect(jsonPath("$.data.items[0].courseId").value(Long.toString(pubCourse2)))
                    .andExpect(jsonPath("$.data.items[0].bookmarked").value(false));

            Integer convStillExists = db.queryForObject(
                    "SELECT COUNT(*) FROM chat_conversation WHERE student_id = ? AND course_id = ?",
                    Integer.class, studentAId, pubCourse2);
            assertThat(convStillExists).isEqualTo(1);
        } finally {
            for (long cid : new long[]{pubCourse1, pubCourse2, draftCourse, unpubCourse}) {
                db.update("DELETE FROM student_course_bookmark WHERE course_id = ?", cid);
                db.update("DELETE FROM chat_message WHERE course_id = ?", cid);
                db.update("DELETE FROM chat_conversation WHERE course_id = ?", cid);
                db.update("DELETE FROM operation_request WHERE scope_key LIKE ?", "course:" + cid + ":%");
                db.update("DELETE FROM chapter WHERE course_id = ?", cid);
                db.update("DELETE FROM course WHERE id = ?", cid);
            }
            db.update("DELETE FROM app_user WHERE login_name LIKE 'bk-test-%'");
        }
    }

    /** 创建并登录测试账号。 */
    private MockHttpSession signIn(String role) throws Exception {
        String name = "bk-test-" + UUID.randomUUID();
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

    /** 查询最新创建的测试用户主键（确保精确校验学生 A）。 */
    private long findLatestTestUserId() {
        return db.queryForObject(
                "SELECT id FROM app_user WHERE login_name LIKE 'bk-test-%' ORDER BY id ASC LIMIT 1",
                Long.class);
    }

    /** 获取会话 CSRF 令牌。 */
    private String csrf(MockHttpSession session) throws Exception {
        return json.readTree(mvc.perform(get("/api/v1/auth/csrf").session(session))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray())
                .at("/data/csrfToken").asString();
    }

    /** 插入指定状态的测试课程并返回 ID。 */
    private long createCourse(String code, String title, String description, String status) {
        db.update("INSERT INTO course(course_code, title, description, status) VALUES (?, ?, ?, ?)",
                code, title, description, status);
        return db.queryForObject("SELECT id FROM course WHERE course_code = ?", Long.class, code);
    }
}

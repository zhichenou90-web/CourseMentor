package com.example.backend;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 验证真实数据库上的课程发布、编辑冲突、目录归属和停用规则。 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class CourseCatalogTests {
    private static final String ADMIN = "/api/v1/admin/courses";
    private static final String STUDENT = "/api/v1/courses";

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    @Autowired PasswordEncoder passwords;

    /** 验证两门课程的独立可见性、下架及发布回执重放。 */
    @Test
    void publishAndUnpublishIsolateTwoCoursesAndKeepOriginalReceipt() throws Exception {
        MockHttpSession admin = signIn("ADMIN");
        MockHttpSession student = signIn("STUDENT");
        String prefix = "目录测试-" + UUID.randomUUID();
        String first = newCourse(admin, prefix + "-甲");
        String second = newCourse(admin, prefix + "-乙");
        String firstPath = ADMIN + "/" + first;
        String secondPath = ADMIN + "/" + second;
        String firstKey = UUID.randomUUID().toString();

        mvc.perform(get(STUDENT + "/" + first).session(student)).andExpect(status().isNotFound());
        change(firstPath, "publish", null, 1, admin).andExpect(status().isBadRequest());
        change(firstPath, "publish", firstKey, 1, admin).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("COURSE_OUTLINE_REQUIRED"));
        String chapter = chapter(admin, firstPath);
        String otherChapter = chapter(admin, secondPath);
        String mockPoint = otherChapter + "/knowledge-points";
        write(post(firstPath + "/chapters/" + mockPoint), admin, Map.of("title", "排序"))
                .andExpect(status().isNotFound());
        String point = point(admin, firstPath, chapter);
        String otherPoint = point(admin, secondPath, otherChapter);
        assertThat(point).isNotEqualTo(otherPoint);

        var original = data(change(firstPath, "publish", firstKey, 1, admin).andExpect(status().isOk()));
        change(secondPath, "publish", UUID.randomUUID().toString(), 1, admin).andExpect(status().isOk());
        mvc.perform(get(ADMIN).session(student)).andExpect(status().isForbidden());
        mvc.perform(get(STUDENT).session(student).param("keyword", prefix))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(2))
                .andExpect(jsonPath("$.data.items[0].courseCode").isNotEmpty())
                .andExpect(jsonPath("$.data.items[0].updatedAt").value(org.hamcrest.Matchers.endsWith("Z")))
                .andExpect(jsonPath("$.data.items[0].chapterCount").value(1));
        mvc.perform(get(STUDENT + "/" + first).session(student))
                .andExpect(jsonPath("$.data.chapters[0].knowledgePoints[0].knowledgePointId").value(point))
                .andExpect(jsonPath("$.data.chapters[0].knowledgePoints.length()").value(1));

        write(patch(firstPath + "/chapters/" + chapter + "/knowledge-points/" + point), admin,
                Map.of("enabled", false, "expectedRevision", 1))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("COURSE_OUTLINE_REQUIRED"));
        String unpublishKey = UUID.randomUUID().toString();
        write(post(firstPath + "/unpublish").header("Idempotency-Key", unpublishKey), admin,
                Map.of("expectedRevision", 2, "reason", "调整课程目录")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("UNPUBLISHED"))
                .andExpect(jsonPath("$.data.reason").value("调整课程目录"));
        assertThat(data(change(firstPath, "publish", firstKey, 1, admin).andExpect(status().isOk()))).isEqualTo(original);
        change(firstPath, "publish", firstKey, 3, admin).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
        mvc.perform(get(STUDENT + "/" + first).session(student)).andExpect(status().isNotFound());
        mvc.perform(get(STUDENT).session(student).param("keyword", prefix))
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.items[0].courseId").value(second));
        assertThat(db.queryForObject("SELECT COUNT(*) FROM audit_event WHERE course_id=? AND action='COURSE_PUBLISH'",
                Integer.class, first)).isEqualTo(1);
    }

    /** 验证过期编辑失败，以及课程简介的省略与清空规则。 */
    @Test
    void rejectsStaleEditsAndPreservesDescriptionUnlessExplicitlyCleared() throws Exception {
        var admin = signIn("ADMIN");
        String path = ADMIN + "/" + newCourse(admin, "修订测试");
        write(patch(path), admin, Map.of("title", "新标题", "expectedRevision", 1))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.description").value("简介"));
        write(patch(path), admin, Map.of("title", "过期编辑", "expectedRevision", 1))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("VERSION_CONFLICT"));
        var clear = json.readTree("{\"description\":null,\"expectedRevision\":2}");
        write(patch(path), admin, clear).andExpect(status().isOk()).andExpect(jsonPath("$.data.description").isEmpty());
        String chapterId = chapter(admin, path);
        String chapterPath = path + "/chapters/" + chapterId;
        write(patch(chapterPath), admin, Map.of("title", "新版", "enabled", false, "sortOrder", 5, "expectedRevision", 1))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.enabled").value(false));
        write(patch(chapterPath), admin, Map.of("title", "旧版", "expectedRevision", 1))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("VERSION_CONFLICT"));
    }

    /** 验证已发布题目依赖可阻止相关章节和知识点停用。 */
    @Test
    void blocksDisablingNodesWithCurrentPublishedResources() throws Exception {
        var admin = signIn("ADMIN");
        String courseId = newCourse(admin, "依赖检查");
        String path = ADMIN + "/" + courseId;
        String chapterId = chapter(admin, path);
        String pointId = point(admin, path, chapterId);
        write(post(path + "/chapters/" + chapterId + "/knowledge-points"), admin, Map.of("title", "排序"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DUPLICATE_NAME"));
        db.update("INSERT INTO question(course_id) VALUES (?)", courseId);
        Long questionId = db.queryForObject("SELECT id FROM question WHERE course_id=?", Long.class, courseId);
        db.update("""
                INSERT INTO question_version(course_id, question_id, version_no, chapter_id, knowledge_point_id,
                  stem, options_json, correct_option_key, explanation, difficulty, source_note, license_note, review_status)
                VALUES (?, ?, 1, ?, ?, '样例题', JSON_ARRAY(), 'A', '说明', 'EASY', '自编', '验证', 'APPROVED')
                """, courseId, questionId, chapterId, pointId);
        db.update("""
                UPDATE question SET current_version_id = (
                  SELECT id FROM question_version WHERE question_id = ?
                ) WHERE id = ?
                """, questionId, questionId);

        String chapterPath = path + "/chapters/" + chapterId;
        var patch = Map.of("enabled", false, "expectedRevision", 1);
        write(patch(chapterPath), admin, patch).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("RESOURCE_IN_USE"))
                .andExpect(jsonPath("$.dependencies.questions").value(1));
        write(patch(chapterPath + "/knowledge-points/" + pointId), admin, patch)
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("RESOURCE_IN_USE"));
    }

    /** 创建测试课程并返回字符串标识。 */
    private String newCourse(MockHttpSession admin, String title) throws Exception {
        return data(write(post(ADMIN), admin, Map.of("title", title, "description", "简介"))
                .andExpect(status().isCreated())).at("/courseId").asString();
    }

    /** 在测试课程下创建章节并返回标识。 */
    private String chapter(MockHttpSession admin, String path) throws Exception {
        return data(write(post(path + "/chapters"), admin, Map.of("title", "基础概念", "sortOrder", 0))
                .andExpect(status().isCreated())).at("/chapterId").asString();
    }

    /** 在测试章节下创建知识点并返回标识。 */
    private String point(MockHttpSession admin, String path, String chapter) throws Exception {
        return data(write(post(path + "/chapters/" + chapter + "/knowledge-points"), admin, Map.of("title", "排序"))
                .andExpect(status().isCreated())).at("/knowledgePointId").asString();
    }

    /** 携带修订号及可选幂等键提交课程状态变更请求。 */
    private ResultActions change(String path, String action, String key, int version, MockHttpSession session)
            throws Exception {
        var request = post(path + "/" + action);
        if (key != null) request.header("Idempotency-Key", key);
        return write(request, session, Map.of("expectedRevision", version));
    }

    /** 创建指定角色的测试账号并登录取得会话。 */
    private MockHttpSession signIn(String role) throws Exception {
        String name = "test-" + UUID.randomUUID();
        String password = UUID.randomUUID().toString();
        db.update("INSERT INTO app_user(login_name, display_name, role, password_hash) VALUES (?, ?, ?, ?)",
                name, role, role, passwords.encode(password));
        var session = new MockHttpSession();
        write(post("/api/v1/auth/login"), session, Map.of("loginName", name, "password", password))
                .andExpect(status().isOk());
        return session;
    }

    /** 获取测试会话的 CSRF 令牌后提交业务请求。 */
    private ResultActions write(MockHttpServletRequestBuilder req, MockHttpSession session, Object payload) throws Exception {
        String token = data(mvc.perform(get("/api/v1/auth/csrf").session(session)).andExpect(status().isOk()))
                .at("/csrfToken").asString();
        return mvc.perform(req.session(session).header("X-CSRF-Token", token)
                .contentType("application/json").content(json.writeValueAsBytes(payload)));
    }

    /** 解析统一响应中的业务数据字段。 */
    private JsonNode data(ResultActions response) throws Exception {
        return json.readTree(response.andReturn().getResponse().getContentAsByteArray()).at("/data");
    }
}

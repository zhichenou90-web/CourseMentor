package com.example.backend;

import com.example.backend.config.AppProperties;
import com.example.backend.module.rag.ExecutionRegistry;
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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 验证 M2 在线执行凭据、双课程检索范围隔离、scopeRevision 变更拦截、证据复核与管理端检索测试权限。 */
@SpringBootTest(properties = "app.document-jobs.enabled=false")
@AutoConfigureMockMvc
@Transactional
class RagRetrievalTests {
    @TempDir static Path storage;

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    @Autowired PasswordEncoder passwords;
    @Autowired AppProperties app;
    @Autowired ExecutionRegistry registry;

    /** 将测试裁片指向隔离临时目录，避免污染本机数据。 */
    @DynamicPropertySource
    static void registerStorage(DynamicPropertyRegistry registry) {
        registry.add("app.storage.data-root", () -> storage.toString());
    }

    /** 验证跨课程硬隔离、停用切片触发 SCOPE_CHANGED、图片外发授权门控及管理端入口权限。 */
    @Test
    void internalEvidenceIsolationScopeRevisionAndAdminAccess() throws Exception {
        var admin = signIn("ADMIN");
        var student = signIn("STUDENT");

        long courseA = createCourse("数据结构与算法");
        long courseB = createCourse("对照小样本课程");
        var dataA = seedPublishedChunk(courseA, "线性表", "单链表", "课程 A 单链表说明", true);
        var dataB = seedPublishedChunk(courseB, "线性表", "单链表", "课程 B 同名概念对照说明", false);

        // 1. 公开检索测试入口：学生被拒 403；跨课程章节被拒 422；无已发布资料课程返回 NO_PUBLISHED_DOCUMENTS
        mvc.perform(post("/api/v1/admin/courses/" + courseA + "/retrieval-tests")
                        .session(student).header("X-CSRF-Token", csrf(student))
                        .contentType("application/json").content(json.writeValueAsBytes(Map.of("query", "单链表"))))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/admin/courses/" + courseA + "/retrieval-tests")
                        .session(admin).header("X-CSRF-Token", csrf(admin))
                        .contentType("application/json")
                        .content(json.writeValueAsBytes(Map.of("query", "单链表", "chapterId", dataB.chapterId))))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("INVALID_FILTER"));
        long emptyCourse = createCourse("空资料课程");
        mvc.perform(post("/api/v1/admin/courses/" + emptyCourse + "/retrieval-tests")
                        .session(admin).header("X-CSRF-Token", csrf(admin))
                        .contentType("application/json").content(json.writeValueAsBytes(Map.of("query", "任意问题"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.outcome").value("NO_PUBLISHED_DOCUMENTS"));

        // 2. 签发课程 A 短期执行凭据并校验认证与工具授权边界
        var execA = registry.issue("RETRIEVAL_TEST", 1L, "ADMIN", courseA, null, null,
                Set.of("retrieval_scope", "retrieval_chunks", "evidence_resolution", "evidence_images"), "init", 60);
        String baseA = "/internal/v1/executions/" + execA.executionId();
        String serviceAuth = "Bearer " + app.getInternalAuth().getInboundToken();

        mvc.perform(get(baseA + "/retrieval-scope")).andExpect(status().isUnauthorized());
        mvc.perform(get(baseA + "/retrieval-scope").header("Authorization", serviceAuth)
                        .header(ExecutionRegistry.TOKEN_HEADER, "0".repeat(64)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("EXECUTION_TOKEN_FORBIDDEN"));

        // 3. 课程 A 的 retrieval-scope 与 retrieval-chunks 绝不包含课程 B 数据
        var scopeBody = json.readTree(mvc.perform(get(baseA + "/retrieval-scope")
                        .header("Authorization", serviceAuth)
                        .header(ExecutionRegistry.TOKEN_HEADER, execA.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.courseId").value(Long.toString(courseA)))
                .andExpect(jsonPath("$.data.publishedVersions.length()").value(1))
                .andExpect(jsonPath("$.data.publishedVersions[0].versionId").value(Long.toString(dataA.versionId)))
                .andReturn().getResponse().getContentAsByteArray()).at("/data");
        String scopeRevision = scopeBody.at("/scopeRevision").asString();

        mvc.perform(get(baseA + "/retrieval-chunks").param("scopeRevision", scopeRevision)
                        .header("Authorization", serviceAuth)
                        .header(ExecutionRegistry.TOKEN_HEADER, execA.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].chunkId").value(Long.toString(dataA.chunkId)));

        // 3b. 当执行凭据未锁章节但传入可选 chapterId 时，scope 与 chunks 口径必须一致不再触发 409 SCOPE_CHANGED
        String chScopeRevision = json.readTree(mvc.perform(get(baseA + "/retrieval-scope")
                        .param("chapterId", Long.toString(dataA.chapterId))
                        .header("Authorization", serviceAuth)
                        .header(ExecutionRegistry.TOKEN_HEADER, execA.token()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray())
                .at("/data/scopeRevision").asString();
        mvc.perform(get(baseA + "/retrieval-chunks")
                        .param("scopeRevision", chScopeRevision)
                        .param("chapterId", Long.toString(dataA.chapterId))
                        .header("Authorization", serviceAuth)
                        .header(ExecutionRegistry.TOKEN_HEADER, execA.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].chapterId").value(Long.toString(dataA.chapterId)));

        // 4. evidence-resolution 混入课程 B 切片时，课程 B 切片必须被隔离排除
        var resolvePayload = Map.of("scopeRevision", scopeRevision, "candidates", List.of(
                Map.of("versionId", Long.toString(dataA.versionId), "chunkId", Long.toString(dataA.chunkId)),
                Map.of("versionId", Long.toString(dataB.versionId), "chunkId", Long.toString(dataB.chunkId))));
        mvc.perform(post(baseA + "/evidence-resolution")
                        .header("Authorization", serviceAuth)
                        .header(ExecutionRegistry.TOKEN_HEADER, execA.token())
                        .contentType("application/json").content(json.writeValueAsBytes(resolvePayload)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.evidence.length()").value(1))
                .andExpect(jsonPath("$.data.evidence[0].chunkId").value(Long.toString(dataA.chunkId)))
                .andExpect(jsonPath("$.data.excluded.length()").value(1))
                .andExpect(jsonPath("$.data.excluded[0].reason").value("NOT_FOUND_OR_CROSS_COURSE"));

        // 5. 图片外发授权门控：开启时返回 PNG，撤销授权后立即返回 403
        mvc.perform(get(baseA + "/evidence-images/" + dataA.assetId)
                        .header("Authorization", serviceAuth)
                        .header(ExecutionRegistry.TOKEN_HEADER, execA.token()))
                .andExpect(status().isOk())
                .andExpect(content().contentType("image/png"));
        db.update("UPDATE document_version SET external_image_processing_allowed=0 WHERE id=?", dataA.versionId);
        mvc.perform(get(baseA + "/evidence-images/" + dataA.assetId)
                        .header("Authorization", serviceAuth)
                        .header(ExecutionRegistry.TOKEN_HEADER, execA.token()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("EXTERNAL_IMAGE_NOT_ALLOWED"));

        // 6. 停用课程 A 切片后，旧 scopeRevision 拉语料必须返回 409 SCOPE_CHANGED，复核将其排除，且 evidence-images 拒读
        db.update("UPDATE knowledge_chunk SET is_enabled=0 WHERE id=?", dataA.chunkId);
        mvc.perform(get(baseA + "/evidence-images/" + dataA.assetId)
                        .header("Authorization", serviceAuth)
                        .header(ExecutionRegistry.TOKEN_HEADER, execA.token()))
                .andExpect(status().isNotFound());
        mvc.perform(get(baseA + "/retrieval-chunks").param("scopeRevision", scopeRevision)
                        .header("Authorization", serviceAuth)
                        .header(ExecutionRegistry.TOKEN_HEADER, execA.token()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SCOPE_CHANGED"));
        mvc.perform(post(baseA + "/evidence-resolution")
                        .header("Authorization", serviceAuth)
                        .header(ExecutionRegistry.TOKEN_HEADER, execA.token())
                        .contentType("application/json").content(json.writeValueAsBytes(Map.of(
                                "scopeRevision", scopeRevision,
                                "candidates", List.of(Map.of("versionId", Long.toString(dataA.versionId),
                                        "chunkId", Long.toString(dataA.chunkId)))))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.evidence.length()").value(0))
                .andExpect(jsonPath("$.data.excluded[0].reason").value("CHUNK_DISABLED"));

        // 7. 恢复切片后验证：学生端凭据在课程下架后不得读取 evidence-images
        db.update("UPDATE knowledge_chunk SET is_enabled=1 WHERE id=?", dataA.chunkId);
        db.update("UPDATE document_version SET external_image_processing_allowed=1 WHERE id=?", dataA.versionId);
        var execStudent = registry.issue("CHAT", 2L, "STUDENT", courseA, null, null,
                Set.of("evidence_images"), "rev-stu", 60);
        String baseStu = "/internal/v1/executions/" + execStudent.executionId();
        mvc.perform(get(baseStu + "/evidence-images/" + dataA.assetId)
                        .header("Authorization", serviceAuth)
                        .header(ExecutionRegistry.TOKEN_HEADER, execStudent.token()))
                .andExpect(status().isOk());
        db.update("UPDATE course SET status='UNPUBLISHED' WHERE id=?", courseA);
        mvc.perform(get(baseStu + "/evidence-images/" + dataA.assetId)
                        .header("Authorization", serviceAuth)
                        .header(ExecutionRegistry.TOKEN_HEADER, execStudent.token()))
                .andExpect(status().isNotFound());
        registry.revoke(execStudent.executionId());

        // 8. 撤销凭据后再次访问返回 403
        registry.revoke(execA.executionId());
        mvc.perform(get(baseA + "/retrieval-scope")
                        .header("Authorization", serviceAuth)
                        .header(ExecutionRegistry.TOKEN_HEADER, execA.token()))
                .andExpect(status().isForbidden());
        assertThat(scopeRevision).hasSize(64);
    }

    /** 保存课程测试夹具的标识集合。 */
    private record Seeded(long chapterId, long pointId, long versionId, long chunkId, long assetId) {}

    /** 在事务内创建独立已发布课程。 */
    private long createCourse(String title) {
        String code = "c-" + UUID.randomUUID();
        db.update("INSERT INTO course(course_code, title, status) VALUES (?, ?, 'PUBLISHED')", code, title);
        return db.queryForObject("SELECT id FROM course WHERE course_code = ?", Long.class, code);
    }

    /** 在指定课程下构造一份已发布且索引就绪的资料版本、裁片与审核通过切片。 */
    private Seeded seedPublishedChunk(long courseId, String chapterTitle, String pointTitle,
                                      String content, boolean allowImageExternal) throws Exception {
        db.update("INSERT INTO chapter(course_id, title) VALUES (?, ?)", courseId, chapterTitle);
        long chapterId = db.queryForObject("SELECT id FROM chapter WHERE course_id=?", Long.class, courseId);
        db.update("INSERT INTO knowledge_point(course_id, chapter_id, title) VALUES (?, ?, ?)",
                courseId, chapterId, pointTitle);
        long pointId = db.queryForObject("SELECT id FROM knowledge_point WHERE chapter_id=?", Long.class, chapterId);
        db.update("INSERT INTO course_document(course_id, chapter_id) VALUES (?, ?)", courseId, chapterId);
        long docId = db.queryForObject("SELECT id FROM course_document WHERE course_id=?", Long.class, courseId);
        db.update("""
                INSERT INTO document_version(course_id, document_id, version_no, title, original_file_key,
                  source_note, license_note, local_demo_use, student_preview_allowed,
                  external_text_processing_allowed, external_image_processing_allowed, review_status, index_status)
                VALUES (?, ?, 1, '测试资料', ?, '自编', '测试授权', 1, 1, 1, ?, 'APPROVED', 'READY')
                """, courseId, docId, "raw/" + UUID.randomUUID() + ".pdf", allowImageExternal ? 1 : 0);
        long versionId = db.queryForObject("SELECT id FROM document_version WHERE document_id=?", Long.class, docId);
        db.update("UPDATE course_document SET current_version_id=? WHERE id=?", versionId, docId);
        db.update("""
                INSERT INTO document_job(course_id, document_version_id, job_type, status, attempt_no)
                VALUES (?, ?, 'INDEX', 'SUCCEEDED', 1)
                """, courseId, versionId);

        String assetFileKey = "parsed/assets/" + UUID.randomUUID() + ".png";
        Path assetPath = storage.resolve(assetFileKey);
        Files.createDirectories(assetPath.getParent());
        Files.write(assetPath, new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0});
        db.update("""
                INSERT INTO document_asset(course_id, document_version_id, asset_key, asset_type, pdf_page, file_key, extract_source)
                VALUES (?, ?, 'p1-fig-1', 'FIGURE', 1, ?, 'VECTOR_CROP')
                """, courseId, versionId, assetFileKey);
        long assetId = db.queryForObject("SELECT id FROM document_asset WHERE document_version_id=?", Long.class, versionId);

        db.update("""
                INSERT INTO knowledge_chunk(course_id, document_version_id, chapter_id, knowledge_point_id, asset_id,
                  chunk_no, title, kind, content, pdf_page_from, pdf_page_to, review_status, is_enabled)
                VALUES (?, ?, ?, ?, ?, 1, '图 2.1 单链表', 'FIGURE', ?, 1, 1, 'APPROVED', 1)
                """, courseId, versionId, chapterId, pointId, assetId, content);
        long chunkId = db.queryForObject("SELECT id FROM knowledge_chunk WHERE document_version_id=?", Long.class, versionId);
        return new Seeded(chapterId, pointId, versionId, chunkId, assetId);
    }

    /** 在回滚事务中创建并登录指定角色的测试账号。 */
    private MockHttpSession signIn(String role) throws Exception {
        String name = "rag-test-" + UUID.randomUUID();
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

    /** 获取模拟浏览器会话的 CSRF 令牌。 */
    private String csrf(MockHttpSession session) throws Exception {
        return json.readTree(mvc.perform(get("/api/v1/auth/csrf").session(session))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray())
                .at("/data/csrfToken").asString();
    }
}

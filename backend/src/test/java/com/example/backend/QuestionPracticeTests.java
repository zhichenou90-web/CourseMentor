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
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 验证 M3 带图正式题库、CSV 批量导入、学生在线练习幂等判分、错题本、学习统计、课程下架只读历史与内部学情工具。 */
@SpringBootTest(properties = "app.document-jobs.enabled=false")
@AutoConfigureMockMvc
@Transactional
class QuestionPracticeTests {
    @TempDir static Path storage;

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    @Autowired PasswordEncoder passwords;
    @Autowired AppProperties app;
    @Autowired ExecutionRegistry registry;

    /** 将测试题库静态图片目录指向独立临时路径，避免污染本机数据。 */
    @DynamicPropertySource
    static void registerStorage(DynamicPropertyRegistry registry) {
        registry.add("app.storage.data-root", () -> storage.toString());
    }

    /** 端到端验证管理员带图录题/CSV 导入/版本流转与学生答题幂等、错题统计、跨生隔离及下架只读历史。 */
    @Test
    void fullQuestionLifecyclePracticeStatsAndIsolation() throws Exception {
        var admin = signIn("ADMIN");
        var studentA = signIn("STUDENT");
        var studentB = signIn("STUDENT");

        long courseId = createPublishedCourse("数据结构与算法");
        long otherCourseId = createPublishedCourse("操作系统对照课");
        var outline = seedOutline(courseId, "第 2 章 线性表", "单链表");
        long otherAssetId = uploadPngAsset(admin, otherCourseId, "其他课程配图");

        // 1. 权限与图片校验：学生访问管理端 403；伪造图片返回 415；正常 PNG 返回 201
        mvc.perform(get("/api/v1/admin/courses/" + courseId + "/questions").session(studentA))
                .andExpect(status().isForbidden());
        var fakeImg = new MockMultipartFile("file", "bad.png", "image/png", "not-a-png".getBytes(StandardCharsets.UTF_8));
        mvc.perform(multipart("/api/v1/admin/courses/" + courseId + "/question-assets")
                        .file(fakeImg).session(admin).header("X-CSRF-Token", csrf(admin)))
                .andExpect(status().isUnsupportedMediaType());
        long stemAssetId = uploadPngAsset(admin, courseId, "单链表结点指针示意图");
        long expAssetId = uploadPngAsset(admin, courseId, "头插法指针修改步骤图");

        // 2. 跨课程图片引用必须被拒 422
        var badDraft = Map.ofEntries(
                Map.entry("chapterId", Long.toString(outline.chapterId)),
                Map.entry("knowledgePointId", Long.toString(outline.pointId)),
                Map.entry("questionType", "SINGLE_CHOICE"),
                Map.entry("stem", "跨课图片测试题"),
                Map.entry("stemImageAssetIds", List.of(Long.toString(otherAssetId))),
                Map.entry("options", List.of(
                        Map.of("key", "A", "text", "O(1)"),
                        Map.of("key", "B", "text", "O(n)"))),
                Map.entry("correctOptionKey", "A"),
                Map.entry("explanation", "解析说明"),
                Map.entry("difficulty", "EASY"),
                Map.entry("sourceNote", "自编"),
                Map.entry("licenseNote", "本地演示")
        );
        mvc.perform(post("/api/v1/admin/courses/" + courseId + "/questions")
                        .session(admin).header("X-CSRF-Token", csrf(admin))
                        .contentType("application/json").content(json.writeValueAsBytes(badDraft)))
                .andExpect(status().isUnprocessableEntity());

        // 3. 管理员录入带图正式单选题 → 编辑（含修订冲突 409）→ 提审 → 审核通过 → 发布
        var draft = Map.ofEntries(
                Map.entry("chapterId", Long.toString(outline.chapterId)),
                Map.entry("knowledgePointId", Long.toString(outline.pointId)),
                Map.entry("questionType", "SINGLE_CHOICE"),
                Map.entry("stem", "已知前驱指针时，在单链表中插入新结点的时间复杂度为？"),
                Map.entry("stemImageAssetIds", List.of(Long.toString(stemAssetId))),
                Map.entry("options", List.of(
                        Map.of("key", "A", "text", "O(1)"),
                        Map.of("key", "B", "text", "O(n)"),
                        Map.of("key", "C", "text", "O(log n)"))),
                Map.entry("correctOptionKey", "A"),
                Map.entry("explanation", "只需修改两个指针域即可完成插入。"),
                Map.entry("explanationImageAssetIds", List.of(Long.toString(expAssetId))),
                Map.entry("difficulty", "EASY"),
                Map.entry("sourceNote", "自编题库"),
                Map.entry("licenseNote", "本地答辩演示")
        );
        var created = json.readTree(mvc.perform(post("/api/v1/admin/courses/" + courseId + "/questions")
                        .session(admin).header("X-CSRF-Token", csrf(admin))
                        .contentType("application/json").content(json.writeValueAsBytes(draft)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.availabilityStatus").value("UNPUBLISHED"))
                .andExpect(jsonPath("$.data.reviewStatus").value("DRAFT"))
                .andReturn().getResponse().getContentAsByteArray()).at("/data");
        String qId = created.at("/questionId").asString();
        String v1Id = created.at("/versionId").asString();

        // 未发布时学生不可见该题及配图
        mvc.perform(get("/api/v1/courses/" + courseId + "/exercise-questions").session(studentA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(0));
        mvc.perform(get("/api/v1/courses/" + courseId + "/question-assets/" + stemAssetId).session(studentA))
                .andExpect(status().isNotFound());

        // 修订号过期编辑返回 409，正确修订号更新成功（rev 1 -> 2）
        mvc.perform(patch("/api/v1/admin/courses/" + courseId + "/questions/" + qId + "/versions/" + v1Id)
                        .session(admin).header("X-CSRF-Token", csrf(admin))
                        .contentType("application/json").content(json.writeValueAsBytes(Map.of("expectedRevision", 99, "difficulty", "MEDIUM"))))
                .andExpect(status().isConflict());
        mvc.perform(patch("/api/v1/admin/courses/" + courseId + "/questions/" + qId + "/versions/" + v1Id)
                        .session(admin).header("X-CSRF-Token", csrf(admin))
                        .contentType("application/json").content(json.writeValueAsBytes(Map.of("expectedRevision", 1, "difficulty", "MEDIUM"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.revision").value(2));

        // 提审（rev 2 -> 3）→ 审核通过（rev 3 -> 4）→ 发布（rev 4 -> 5）
        mvc.perform(post("/api/v1/admin/courses/" + courseId + "/questions/" + qId + "/versions/" + v1Id + "/submit-review")
                        .session(admin).header("X-CSRF-Token", csrf(admin)).header("Idempotency-Key", "sub-1")
                        .contentType("application/json").content(json.writeValueAsBytes(Map.of("expectedRevision", 2))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reviewStatus").value("PENDING_REVIEW"));
        mvc.perform(post("/api/v1/admin/courses/" + courseId + "/questions/" + qId + "/versions/" + v1Id + "/review")
                        .session(admin).header("X-CSRF-Token", csrf(admin)).header("Idempotency-Key", "rev-1")
                        .contentType("application/json").content(json.writeValueAsBytes(Map.of("decision", "APPROVE", "expectedRevision", 3))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reviewStatus").value("APPROVED"));
        mvc.perform(post("/api/v1/admin/courses/" + courseId + "/questions/" + qId + "/publish")
                        .session(admin).header("X-CSRF-Token", csrf(admin)).header("Idempotency-Key", "pub-1")
                        .contentType("application/json").content(json.writeValueAsBytes(Map.of("versionId", v1Id, "expectedRevision", 4))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.availabilityStatus").value("PUBLISHED"));

        // 4. CSV 批量导入预检（先错误行再重复预警确认入草稿）
        String badCsv = "chapterId,knowledgePointId,stem,optionA,optionB,optionC,optionD,correctOptionKey,explanation,difficulty,sourceNote,licenseNote\n"
                + outline.chapterId + "," + outline.pointId + ",测试题干,选项1,选项2,,,D,解析,EASY,自编,授权\n";
        mvc.perform(multipart("/api/v1/admin/courses/" + courseId + "/question-imports/preview")
                        .file(new MockMultipartFile("file", "bad.csv", "text/csv", badCsv.getBytes(StandardCharsets.UTF_8)))
                        .session(admin).header("X-CSRF-Token", csrf(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.invalidCount").value(1))
                .andExpect(jsonPath("$.data.rowErrors[0].field").value("correctOptionKey"));

        String okCsv = "chapterId,knowledgePointId,stem,optionA,optionB,optionC,optionD,correctOptionKey,explanation,difficulty,sourceNote,licenseNote\n"
                + outline.chapterId + "," + outline.pointId
                + ",\"已知前驱指针时，在单链表中插入新结点的时间复杂度为？\",O(1),O(n),,,A,修改指针即可,EASY,自编,本地演示\n";
        var csvPreview = json.readTree(mvc.perform(multipart("/api/v1/admin/courses/" + courseId + "/question-imports/preview")
                        .file(new MockMultipartFile("file", "ok.csv", "text/csv", okCsv.getBytes(StandardCharsets.UTF_8)))
                        .session(admin).header("X-CSRF-Token", csrf(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.validCount").value(1))
                .andExpect(jsonPath("$.data.warnings.length()").value(1))
                .andReturn().getResponse().getContentAsByteArray()).at("/data");
        String previewId = csvPreview.at("/previewId").asString();

        // 未勾选忽略重复预警应被拒绝 422，勾选后确认导入草稿成功
        mvc.perform(post("/api/v1/admin/courses/" + courseId + "/question-imports/confirm")
                        .session(admin).header("X-CSRF-Token", csrf(admin)).header("Idempotency-Key", "csv-1")
                        .contentType("application/json").content(json.writeValueAsBytes(Map.of("previewId", previewId, "acceptDuplicateWarnings", false))))
                .andExpect(status().isUnprocessableEntity());
        mvc.perform(post("/api/v1/admin/courses/" + courseId + "/question-imports/confirm")
                        .session(admin).header("X-CSRF-Token", csrf(admin)).header("Idempotency-Key", "csv-2")
                        .contentType("application/json").content(json.writeValueAsBytes(Map.of("previewId", previewId, "acceptDuplicateWarnings", true))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.importedCount").value(1));

        // 5. 学生正式练习：仅看到已发布题目且不泄漏标准答案；可读取受权配图
        var exJson = json.readTree(mvc.perform(get("/api/v1/courses/" + courseId + "/exercise-questions").session(studentA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.items[0].questionId").value(qId))
                .andExpect(jsonPath("$.data.items[0].stemImages[0].assetId").value(Long.toString(stemAssetId)))
                .andReturn().getResponse().getContentAsByteArray()).at("/data/items/0");
        assertThat(exJson.has("correctOptionKey")).isFalse();
        assertThat(exJson.has("explanation")).isFalse();

        mvc.perform(get("/api/v1/courses/" + courseId + "/question-assets/" + stemAssetId).session(studentA))
                .andExpect(status().isOk())
                .andExpect(content().contentType("image/png"));

        // 6. 学生提交错误答案 + 同一幂等键重放防重 + 再次提交正确答案
        var wrongSubmit = Map.of("questionId", qId, "questionVersionId", v1Id, "selectedOptionKey", "B");
        var firstAttempt = json.readTree(mvc.perform(post("/api/v1/courses/" + courseId + "/answer-attempts")
                        .session(studentA).header("X-CSRF-Token", csrf(studentA)).header("Idempotency-Key", "ans-1")
                        .contentType("application/json").content(json.writeValueAsBytes(wrongSubmit)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.isCorrect").value(false))
                .andExpect(jsonPath("$.data.correctOptionKey").value("A"))
                .andExpect(jsonPath("$.data.explanationImages[0].assetId").value(Long.toString(expAssetId)))
                .andReturn().getResponse().getContentAsByteArray()).at("/data");
        String firstAttemptId = firstAttempt.at("/attemptId").asString();

        // 重复提交同一幂等键：必须原样返回同一 attemptId 且不重复计数
        mvc.perform(post("/api/v1/courses/" + courseId + "/answer-attempts")
                        .session(studentA).header("X-CSRF-Token", csrf(studentA)).header("Idempotency-Key", "ans-1")
                        .contentType("application/json").content(json.writeValueAsBytes(wrongSubmit)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.attemptId").value(firstAttemptId));

        // 换新幂等键提交正确答案
        mvc.perform(post("/api/v1/courses/" + courseId + "/answer-attempts")
                        .session(studentA).header("X-CSRF-Token", csrf(studentA)).header("Idempotency-Key", "ans-2")
                        .contentType("application/json")
                        .content(json.writeValueAsBytes(Map.of("questionId", qId, "questionVersionId", v1Id, "selectedOptionKey", "A"))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.isCorrect").value(true));

        // 7. 核验学生 A 统计与错题，同时核验学生 B 数据严格隔离
        mvc.perform(get("/api/v1/me/courses/" + courseId + "/statistics").session(studentA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.validAttempts").value(2))
                .andExpect(jsonPath("$.data.correctCount").value(1))
                .andExpect(jsonPath("$.data.wrongCount").value(1))
                .andExpect(jsonPath("$.data.accuracy").value(0.5))
                .andExpect(jsonPath("$.data.knowledgePoints[0].sampleStatus").value("LOW_SAMPLE"));
        mvc.perform(get("/api/v1/me/courses/" + courseId + "/wrong-questions").session(studentA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.items[0].wrongCount").value(1))
                .andExpect(jsonPath("$.data.items[0].canPractice").value(true));

        mvc.perform(get("/api/v1/me/courses/" + courseId + "/statistics").session(studentB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.validAttempts").value(0))
                .andExpect(jsonPath("$.data.accuracy").doesNotExist());
        mvc.perform(get("/api/v1/me/courses/" + courseId + "/wrong-questions").session(studentB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(0));

        // 8. 核验内部在线工具：同口径统计 + 最小化错题摘要（带图片简述、不泄露标准答案）
        long studentAId = Long.parseLong(json.readTree(mvc.perform(get("/api/v1/auth/me").session(studentA))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray()).at("/data/userId").asString());
        var exec = registry.issue("CHAT", studentAId, "STUDENT", courseId, null, null,
                Set.of("course_outline", "learning_statistics", "wrong_question_summaries"), "rev-0", 60);
        String serviceAuth = "Bearer " + app.getInternalAuth().getInboundToken();
        mvc.perform(get("/internal/v1/executions/" + exec.executionId() + "/learning-statistics")
                        .header("Authorization", serviceAuth).header(ExecutionRegistry.TOKEN_HEADER, exec.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.validAttempts").value(2))
                .andExpect(jsonPath("$.data.accuracy").value(0.5));
        var agentWrong = json.readTree(mvc.perform(get("/internal/v1/executions/" + exec.executionId() + "/wrong-question-summaries")
                        .header("Authorization", serviceAuth).header(ExecutionRegistry.TOKEN_HEADER, exec.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].imageAltTexts[0]").value("单链表结点指针示意图"))
                .andReturn().getResponse().getContentAsByteArray()).at("/data/0");
        assertThat(agentWrong.has("correctOptionKey")).isFalse();
        assertThat(agentWrong.has("explanation")).isFalse();
        registry.revoke(exec.executionId());

        // 9. 题目换版并更换配图发布后：按 questionId 定位返回新版；旧版作答返回 409；本人错题历史旧图仍可读而他人不可读
        long newStemAssetId = uploadPngAsset(admin, courseId, "v2新版配图");
        var v2Draft = Map.ofEntries(
                Map.entry("chapterId", Long.toString(outline.chapterId())),
                Map.entry("knowledgePointId", Long.toString(outline.pointId())),
                Map.entry("questionType", "SINGLE_CHOICE"),
                Map.entry("stem", "v2 更新题干：单链表头插法？"),
                Map.entry("stemImageAssetIds", List.of(Long.toString(newStemAssetId))),
                Map.entry("options", List.of(
                        Map.of("key", "A", "text", "O(1)"),
                        Map.of("key", "B", "text", "O(n)")
                )),
                Map.entry("correctOptionKey", "A"),
                Map.entry("explanation", "v2 解析说明"),
                Map.entry("explanationImageAssetIds", List.of()),
                Map.entry("difficulty", "EASY"),
                Map.entry("sourceNote", "习题册第 2 题"),
                Map.entry("licenseNote", "教研授权")
        );
        var v2 = json.readTree(mvc.perform(post("/api/v1/admin/courses/" + courseId + "/questions/" + qId + "/versions")
                        .session(admin).header("X-CSRF-Token", csrf(admin)).header("Idempotency-Key", "ver-2")
                        .contentType("application/json")
                        .content(json.writeValueAsBytes(Map.of("baseVersionId", v1Id, "draft", v2Draft))))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsByteArray()).at("/data");
        String v2Id = v2.at("/versionId").asString();
        mvc.perform(post("/api/v1/admin/courses/" + courseId + "/questions/" + qId + "/versions/" + v2Id + "/review")
                        .session(admin).header("X-CSRF-Token", csrf(admin)).header("Idempotency-Key", "rev-2")
                        .contentType("application/json").content(json.writeValueAsBytes(Map.of("decision", "APPROVE", "expectedRevision", 1))))
                .andExpect(status().isOk());
        mvc.perform(post("/api/v1/admin/courses/" + courseId + "/questions/" + qId + "/publish")
                        .session(admin).header("X-CSRF-Token", csrf(admin)).header("Idempotency-Key", "pub-2")
                        .contentType("application/json").content(json.writeValueAsBytes(Map.of("versionId", v2Id, "expectedRevision", 2))))
                .andExpect(status().isOk());

        // 按 questionId 精准定位必返回最新 v2 版本
        mvc.perform(get("/api/v1/courses/" + courseId + "/exercise-questions")
                        .param("questionId", qId).session(studentA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.items[0].questionVersionId").value(v2Id));
        // 管理端与学生本人均可读取题库配图并携带 nosniff 与 CSP 响应头；未作答过 v1 的 studentB 返回 404
        mvc.perform(get("/api/v1/admin/courses/" + courseId + "/question-assets/" + stemAssetId).session(admin))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Content-Security-Policy", "default-src 'none'"));
        mvc.perform(get("/api/v1/courses/" + courseId + "/question-assets/" + stemAssetId).session(studentA))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Content-Security-Policy", "default-src 'none'"));
        mvc.perform(get("/api/v1/courses/" + courseId + "/question-assets/" + stemAssetId).session(studentB))
                .andExpect(status().isNotFound());

        mvc.perform(post("/api/v1/courses/" + courseId + "/answer-attempts")
                        .session(studentA).header("X-CSRF-Token", csrf(studentA)).header("Idempotency-Key", "ans-old-ver")
                        .contentType("application/json")
                        .content(json.writeValueAsBytes(Map.of("questionId", qId, "questionVersionId", v1Id, "selectedOptionKey", "A"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("VERSION_CONFLICT"));

        // 10. 课程下架后：关闭新练习与新答题（409 COURSE_UNAVAILABLE），本人学习历史/统计/错题摘要只读可见
        db.update("UPDATE course SET status = 'UNPUBLISHED' WHERE id = ?", courseId);
        mvc.perform(get("/api/v1/courses/" + courseId + "/exercise-questions").session(studentA))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("COURSE_UNAVAILABLE"));
        mvc.perform(get("/api/v1/me/learning-courses").session(studentA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].courseId").value(Long.toString(courseId)))
                .andExpect(jsonPath("$.data.items[0].readOnly").value(true));
        mvc.perform(get("/api/v1/me/courses/" + courseId + "/wrong-questions").session(studentA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].canPractice").value(false))
                .andExpect(jsonPath("$.data.items[0].stem").doesNotExist());
        mvc.perform(get("/api/v1/me/courses/" + courseId + "/statistics").session(studentA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.validAttempts").value(2));

        // 11. 验证 CSV 预检拦截超长字段（>512 字符来源说明）返回 MAX_LENGTH 行错，避免导入落库 500
        String tooLongSource = "来".repeat(520);
        String oversizeCsv = String.join("\n",
                "chapterId,knowledgePointId,stem,optionA,optionB,optionC,optionD,correctOptionKey,explanation,difficulty,sourceNote,licenseNote",
                String.join(",", Long.toString(outline.chapterId()), Long.toString(outline.pointId()),
                        "超长字段测试题干", "选项A", "选项B", "", "", "A", "解析说明", "EASY", tooLongSource, "自编授权"));
        var oversizeCsvFile = new MockMultipartFile("file", "oversize.csv", "text/csv",
                oversizeCsv.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        mvc.perform(multipart("/api/v1/admin/courses/" + courseId + "/question-imports/preview")
                        .file(oversizeCsvFile).session(admin).header("X-CSRF-Token", csrf(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.invalidCount").value(1))
                .andExpect(jsonPath("$.data.rowErrors[0].field").value("sourceNote"))
                .andExpect(jsonPath("$.data.rowErrors[0].code").value("MAX_LENGTH"));
    }

    /** 保存测试课程目录主键。 */
    private record Outline(long chapterId, long pointId) {}

    /** 在事务内创建已发布测试课程。 */
    private long createPublishedCourse(String title) {
        String code = "qtest-" + UUID.randomUUID();
        db.update("INSERT INTO course(course_code, title, status) VALUES (?, ?, 'PUBLISHED')", code, title);
        return db.queryForObject("SELECT id FROM course WHERE course_code = ?", Long.class, code);
    }

    /** 在指定课程下创建启用的章节与知识点。 */
    private Outline seedOutline(long courseId, String chTitle, String kpTitle) {
        db.update("INSERT INTO chapter(course_id, title, sort_order) VALUES (?, ?, 1)", courseId, chTitle);
        long chId = db.queryForObject("SELECT id FROM chapter WHERE course_id = ?", Long.class, courseId);
        db.update("INSERT INTO knowledge_point(course_id, chapter_id, title, sort_order) VALUES (?, ?, ?, 1)",
                courseId, chId, kpTitle);
        long kpId = db.queryForObject("SELECT id FROM knowledge_point WHERE chapter_id = ?", Long.class, chId);
        return new Outline(chId, kpId);
    }

    /** 上传一张带合法 PNG 魔数的测试题库配图并返回资产 ID。 */
    private long uploadPngAsset(MockHttpSession admin, long courseId, String altText) throws Exception {
        byte[] png = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0};
        var file = new MockMultipartFile("file", "fig.png", "image/png", png);
        var data = json.readTree(mvc.perform(multipart("/api/v1/admin/courses/" + courseId + "/question-assets")
                        .file(file).param("altText", altText)
                        .session(admin).header("X-CSRF-Token", csrf(admin)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsByteArray()).at("/data");
        return Long.parseLong(data.at("/assetId").asString());
    }

    /** 在回滚事务中创建并登录指定角色的测试账号。 */
    private MockHttpSession signIn(String role) throws Exception {
        String name = "q-test-" + UUID.randomUUID();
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

    /** 获取模拟会话的 CSRF 请求头令牌。 */
    private String csrf(MockHttpSession session) throws Exception {
        return json.readTree(mvc.perform(get("/api/v1/auth/csrf").session(session))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray())
                .at("/data/csrfToken").asString();
    }
}

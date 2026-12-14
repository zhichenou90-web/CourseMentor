package com.example.backend;

import com.example.backend.config.AppProperties;
import com.example.backend.module.document.DocumentJobs;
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
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 验证管理员资料接口、上传幂等、课程归属和解析回报的租约约束。 */
@SpringBootTest(properties = "app.document-jobs.enabled=false")
@AutoConfigureMockMvc
@Transactional
class DocumentFlowTests {
    @TempDir static Path storage;

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    @Autowired PasswordEncoder passwords;
    @Autowired AppProperties app;
    @Autowired DocumentJobs documentJobs;

    /** 将测试原件和解析产物放入独立目录，避免碰触现有资料。 */
    @DynamicPropertySource
    static void registerStorage(DynamicPropertyRegistry registry) {
        registry.add("app.storage.data-root", () -> storage.toString());
    }

    /** 验证一次上传只生成一个任务，且成功回报只能属于当前尝试。 */
    @Test
    void uploadAndCallbackStayBoundToCourseAndAttempt() throws Exception {
        var admin = signIn("ADMIN");
        var student = signIn("STUDENT");
        long course = course();
        long another = course();
        String path = "/api/v1/admin/courses/" + course + "/documents";
        String key = UUID.randomUUID().toString();
        String metadata = """
                {"title":"自编解析资料","sourceNote":"自编","licenseNote":"本地验证",
                 "allowedScope":{"localDemoUse":true}}
                """;
        var upload = data(upload(path, admin, key, metadata).andExpect(status().isAccepted()));
        assertThat(data(upload(path, admin, key, metadata).andExpect(status().isAccepted()))).isEqualTo(upload);
        upload(path, admin, key, metadata.replace("自编解析资料", "另一资料"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
        upload(path, student, "different-key", metadata).andExpect(status().isForbidden());
        String document = upload.at("/documentId").asString();
        String version = upload.at("/versionId").asString();
        String job = upload.at("/job/jobId").asString();
        String versionUrl = path + "/" + document + "/versions/" + version;
        mvc.perform(get(versionUrl + "/original").session(admin)).andExpect(status().isOk())
                .andExpect(content().contentType("application/pdf"));
        mvc.perform(get(versionUrl.replace("/" + course + "/documents", "/" + another + "/documents") + "/original")
                .session(admin)).andExpect(status().isNotFound());

        var expiry = Instant.now().plusSeconds(120).truncatedTo(ChronoUnit.MILLIS);
        db.update("UPDATE document_job SET status='RUNNING', lease_expires_at=? WHERE id=?",
                LocalDateTime.ofInstant(expiry, ZoneOffset.UTC), job);
        String lease = leaseToken(course, version, job, expiry);
        String internal = "/internal/v1/document-jobs/" + job + "/attempts/1";
        mvc.perform(get(internal + "/original")).andExpect(status().isUnauthorized());
        mvc.perform(get(internal + "/original").header("Authorization", "Bearer " + app.getInternalAuth().getInboundToken())
                .header("X-Job-Lease", "0".repeat(64))).andExpect(status().isForbidden());
        String pages = json.writeValueAsString(List.of(Map.of("pdfPage", 1, "text", "第一页正文", "warnings", List.of())));
        complete(internal, version, lease, pages).andExpect(status().isOk());
        complete(internal, version, lease, pages).andExpect(status().isOk());
        complete(internal, version, lease, pages.replace("第一页正文", "修改回报"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("RESULT_CONFLICT"));
        mvc.perform(get(versionUrl + "/parsed-pages").session(admin).param("pdfPage", "1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.text").value("第一页正文"));
        mvc.perform(get(path + "/" + document).session(admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.document.availabilityStatus").value("UNPUBLISHED"))
                .andExpect(jsonPath("$.data.versions[0].reviewStatus").value("PENDING_REVIEW"));

        verifyChunkWorkflow(admin, student, course, another, versionUrl, version);
    }

    /** 验证切片请求、回传页范围与校对修订号受到同一版本约束。 */
    private void verifyChunkWorkflow(MockHttpSession admin, MockHttpSession student, long course, long another,
                                     String versionUrl, String version) throws Exception {
        String queue = versionUrl + "/chunk-jobs";
        byte[] request = json.writeValueAsBytes(Map.of("pdfPageFrom", 1, "pdfPageTo", 1, "expectedRevision", 1));
        mvc.perform(post(queue).session(student).header("X-CSRF-Token", csrf(student))
                .header("Idempotency-Key", "student-job").contentType("application/json").content(request))
                .andExpect(status().isForbidden());
        mvc.perform(post(queue).session(admin).header("X-CSRF-Token", csrf(admin))
                .header("Idempotency-Key", "page-error").contentType("application/json")
                .content(json.writeValueAsBytes(Map.of("pdfPageFrom", 1, "pdfPageTo", 2, "expectedRevision", 1))))
                .andExpect(status().isUnprocessableEntity());
        var generatedJob = data(mvc.perform(post(queue).session(admin).header("X-CSRF-Token", csrf(admin))
                .header("Idempotency-Key", "valid-generation").contentType("application/json").content(request))
                .andExpect(status().isAccepted()));
        String job = generatedJob.at("/jobId").asString();
        Instant expiry = Instant.now().plusSeconds(120).truncatedTo(ChronoUnit.MILLIS);
        db.update("UPDATE document_job SET status='RUNNING',lease_expires_at=? WHERE id=?",
                LocalDateTime.ofInstant(expiry, ZoneOffset.UTC), job);
        String lease = leaseToken(course, version, job, expiry);
        String internal = "/internal/v1/document-jobs/" + job + "/attempts/1";
        String content = json.writeValueAsString(List.of(Map.of("pdfPage", 1, "ordinal", 1,
                "title", "自动候选", "content", "链表节点示例")));
        completeChunks(internal, version, lease, content.replace("\"pdfPage\":1", "\"pdfPage\":2"))
                .andExpect(status().isUnprocessableEntity());
        completeChunks(internal, version, lease, content).andExpect(status().isOk());
        completeChunks(internal, version, lease, content).andExpect(status().isOk());

        String path = versionUrl + "/knowledge-chunks";
        var list = data(mvc.perform(get(path).session(admin)).andExpect(status().isOk()));
        assertThat(list.at("/total").intValue()).isEqualTo(1);
        String id = list.at("/items/0/chunkId").asString();
        String chunkPath = "/api/v1/admin/courses/" + course + "/knowledge-chunks/" + id;
        mvc.perform(get("/api/v1/admin/courses/" + another + "/knowledge-chunks/" + id).session(admin))
                .andExpect(status().isNotFound());

        db.update("INSERT INTO chapter(course_id,title) VALUES (?, '测试目录')", another);
        long wrongChapter = db.queryForObject("SELECT id FROM chapter WHERE course_id=?", Long.class, another);
        mvc.perform(patch(chunkPath).session(admin).header("X-CSRF-Token", csrf(admin)).contentType("application/json")
                .content(json.writeValueAsBytes(Map.of("title", "错课", "content", "错课归属",
                        "chapterId", wrongChapter, "expectedRevision", 1)))).andExpect(status().isUnprocessableEntity());
        byte[] correction = json.writeValueAsBytes(Map.of("title", "已校对", "content", "核对原页后的内容", "expectedRevision", 1));
        mvc.perform(patch(chunkPath).session(admin).header("X-CSRF-Token", csrf(admin)).contentType("application/json")
                .content(correction)).andExpect(status().isOk()).andExpect(jsonPath("$.data.revision").value(2));
        mvc.perform(patch(chunkPath).session(admin).header("X-CSRF-Token", csrf(admin)).contentType("application/json")
                .content(correction)).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("VERSION_CONFLICT"));
        verifyBatchReview(admin, course, path, id);
        verifyIndexWorkflow(admin, course, versionUrl, version, id);
    }

    /** 验证授权、租约重试、覆盖核对和发布状态之间的约束。 */
    private void verifyIndexWorkflow(MockHttpSession admin, long course, String versionPath,
                                     String versionId, String enabledChunk) throws Exception {
        int revision = data(mvc.perform(get(versionPath).session(admin)).andExpect(status().isOk()))
                .at("/revision").intValue();
        var reviewed = data(batchReviewAt(admin, versionPath + "/review", "version-review",
                Map.of("decision", "APPROVE", "expectedRevision", revision)).andExpect(status().isOk()));
        var create = Map.of("expectedRevision", reviewed.at("/revision").intValue());
        batchReviewAt(admin, versionPath + "/index-jobs", "unauthorized-index", create).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("EXTERNAL_TEXT_NOT_ALLOWED"));
        assertThat(db.queryForObject("SELECT COUNT(*) FROM document_job WHERE document_version_id=? AND job_type='INDEX'",
                Integer.class, versionId)).isZero();

        db.update("UPDATE document_version SET external_text_processing_allowed=1 WHERE id=?", versionId);
        var queued = data(batchReviewAt(admin, versionPath + "/index-jobs", "index", create).andExpect(status().isAccepted()));
        String job = queued.at("/jobId").asString();
        int indexedRevision = data(mvc.perform(get(versionPath).session(admin)).andExpect(status().isOk()))
                .at("/revision").intValue();
        String internal = "/internal/v1/document-jobs/" + job + "/attempts/";
        String firstLease = indexLease(course, versionId, job, 1, indexedRevision);
        var common = Map.of("versionId", versionId, "expectedRevision", indexedRevision);
        completeIndex(internal + "1/result", firstLease,
                Map.of("versionId", versionId, "expectedRevision", indexedRevision,
                        "outcome", "FAILED", "errorCode", "INDEX_UNAVAILABLE")).andExpect(status().isOk());
        String retry = "/api/v1/admin/courses/" + course + "/document-jobs/" + job + "/retry";
        batchReviewAt(admin, retry, "retry-index", Map.of("expectedAttemptNo", 1)).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.attemptNo").value(2));
        String secondLease = indexLease(course, versionId, job, 2, indexedRevision);
        completeIndex(internal + "1/result", firstLease, Map.of("versionId", versionId, "expectedRevision", indexedRevision,
                "outcome", "FAILED", "errorCode", "INDEX_UNAVAILABLE")).andExpect(status().isConflict());

        var manifest = data(mvc.perform(get(internal + "2/index-input")
                .header("Authorization", "Bearer " + app.getInternalAuth().getInboundToken())
                .header("X-Job-Lease", secondLease)).andExpect(status().isOk()));
        assertThat(manifest.at("/items").size()).isEqualTo(1);
        assertThat(manifest.at("/items/0/chunkId").asString()).isEqualTo(enabledChunk);
        var report = new java.util.HashMap<String, Object>(common);
        report.put("outcome", "SUCCEEDED");
        var coverage = new java.util.HashMap<String, Object>(Map.of("manifestDigest", manifest.at("/digest").asString(),
                "embeddingModel", "text-embedding-v4", "dimensions", 1024, "vectorChunkIds", List.of(enabledChunk),
                "bm25ChunkIds", List.of()));
        report.put("indexCoverage", coverage);
        completeIndex(internal + "2/result", secondLease, report).andExpect(status().isUnprocessableEntity());
        var publish = Map.of("expectedRevision", indexedRevision);
        batchReviewAt(admin, versionPath + "/publish", "early-publish", publish).andExpect(status().isConflict());
        coverage.put("bm25ChunkIds", List.of(enabledChunk));
        completeIndex(internal + "2/result", secondLease, report).andExpect(status().isOk());
        completeIndex(internal + "2/result", secondLease, report).andExpect(status().isOk());
        batchReviewAt(admin, versionPath + "/publish", "publish", publish).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.isCurrentVersion").value(true));

        verifyCrossDocumentChunksAndVersionRebuild(admin, course, versionPath.substring(0, versionPath.indexOf("/versions/")), versionId);
    }

    /** 验证 M1（V008）自动化入库闭环：入库页范围、裁片资产回调、自动目录推荐、质检筛选、一键审核自动发布及学生受权读图。 */
    @Test
    void v008AutomationAssetsQualityAndAutoPublishFlow() throws Exception {
        var admin = signIn("ADMIN");
        var student = signIn("STUDENT");
        long course = course();
        db.update("UPDATE course SET status='PUBLISHED' WHERE id=?", course);
        db.update("INSERT INTO chapter(course_id, title) VALUES (?, '线性表')", course);
        long chapter = db.queryForObject("SELECT id FROM chapter WHERE course_id=?", Long.class, course);
        db.update("INSERT INTO knowledge_point(course_id, chapter_id, title) VALUES (?, ?, '单链表')", course, chapter);
        long point = db.queryForObject("SELECT id FROM knowledge_point WHERE chapter_id=?", Long.class, chapter);

        String path = "/api/v1/admin/courses/" + course + "/documents";
        String metadata = """
                {"title":"数据结构自动入库样本","chapterId":"%s","ingestPageFrom":1,"ingestPageTo":1,
                 "sourceNote":"自编","licenseNote":"本地及模型测试",
                 "allowedScope":{"localDemoUse":true,"studentPreviewAllowed":true,
                                 "externalTextProcessingAllowed":true,"externalImageProcessingAllowed":true}}
                """.formatted(chapter);
        var uploaded = data(upload(path, admin, "v8-upload-1", metadata).andExpect(status().isAccepted()));
        String docId = uploaded.at("/documentId").asString();
        String verId = uploaded.at("/versionId").asString();
        String parseJob = uploaded.at("/job/jobId").asString();
        String versionUrl = path + "/" + docId + "/versions/" + verId;

        mvc.perform(get(versionUrl).session(admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ingestPageFrom").value(1))
                .andExpect(jsonPath("$.data.ingestPageTo").value(1));

        // 完成 PARSE 回调
        Instant parseExpiry = Instant.now().plusSeconds(120).truncatedTo(ChronoUnit.MILLIS);
        db.update("UPDATE document_job SET status='RUNNING', lease_expires_at=? WHERE id=?",
                LocalDateTime.ofInstant(parseExpiry, ZoneOffset.UTC), parseJob);
        String parseLease = leaseToken(course, verId, parseJob, parseExpiry);
        String pages = json.writeValueAsString(List.of(Map.of("pdfPage", 1, "text", "单链表节点示意图", "warnings", List.of())));
        complete("/internal/v1/document-jobs/" + parseJob + "/attempts/1", verId, parseLease, pages)
                .andExpect(status().isOk());

        // 触发 RECHUNK 并验证内部 input 下发课程目录与图片外发授权
        var chunkJob = data(batchReviewAt(admin, versionUrl + "/chunk-jobs", "v8-chunk-1",
                Map.of("pdfPageFrom", 1, "pdfPageTo", 1, "expectedRevision", 1)).andExpect(status().isAccepted()));
        String chunkJobId = chunkJob.at("/jobId").asString();
        Instant chunkExpiry = Instant.now().plusSeconds(120).truncatedTo(ChronoUnit.MILLIS);
        db.update("UPDATE document_job SET status='RUNNING', lease_expires_at=? WHERE id=?",
                LocalDateTime.ofInstant(chunkExpiry, ZoneOffset.UTC), chunkJobId);
        String chunkLease = leaseToken(course, verId, chunkJobId, chunkExpiry);
        String internalChunk = "/internal/v1/document-jobs/" + chunkJobId + "/attempts/1";
        mvc.perform(get(internalChunk + "/input")
                        .header("Authorization", "Bearer " + app.getInternalAuth().getInboundToken())
                        .header("X-Job-Lease", chunkLease))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.externalImageProcessingAllowed").value(true))
                .andExpect(jsonPath("$.data.courseOutline[0].knowledgePoints[0].title").value("单链表"));

        // 构造合法最小 PNG 字节并随切片回调一起提交（含 1 条 WARNING 图示切片和 1 条 ERROR 切片）
        byte[] minimalPng = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0};
        String pngBase64 = java.util.Base64.getEncoder().encodeToString(minimalPng);
        String assetsJson = json.writeValueAsString(List.of(Map.of(
                "assetKey", "p1-fig-1", "assetType", "FIGURE", "pdfPage", 1,
                "bbox", List.of(10.0, 20.0, 120.0, 90.0), "captionText", "图 2.1 单链表",
                "extractSource", "VECTOR_CROP", "mimeType", "image/png", "imageBase64", pngBase64)));
        String chunksJson = json.writeValueAsString(List.of(
                Map.of("pdfPage", 1, "ordinal", 1, "title", "图 2.1 单链表", "content", "head 指向 A，A->next 指向 B",
                        "kind", "FIGURE", "assetKey", "p1-fig-1", "qualityStatus", "WARNING",
                        "qualityFlags", List.of("AUTO_FIGURE_CAPTION"),
                        "recommendedChapterId", chapter, "recommendedKnowledgePointId", point),
                Map.of("pdfPage", 1, "ordinal", 2, "title", "疑似乱码段", "content", "乱码内容",
                        "kind", "TEXT", "qualityStatus", "ERROR", "qualityFlags", List.of("GARBLED_TEXT"))));
        MockMultipartHttpServletRequestBuilder cbReq = multipart(org.springframework.http.HttpMethod.PUT, internalChunk + "/result");
        mvc.perform(cbReq.file(part("metadata", json.writeValueAsString(Map.of(
                                "versionId", verId, "expectedRevision", 1, "outcome", "SUCCEEDED"))))
                        .file(part("chunks", chunksJson))
                        .file(part("assets", assetsJson))
                        .header("Authorization", "Bearer " + app.getInternalAuth().getInboundToken())
                        .header("X-Job-Lease", chunkLease))
                .andExpect(status().isOk());

        // 校验质检总览、按 qualityStatus 筛选及管理端/学生端发布前裁片访问权限
        var warningList = data(mvc.perform(get(versionUrl + "/knowledge-chunks").session(admin)
                        .param("qualityStatus", "WARNING")).andExpect(status().isOk()));
        assertThat(warningList.at("/total").intValue()).isEqualTo(1);
        // 已归类的自动图注只进入含图组，错误切片独立阻止一键发布。
        for (var filter : Map.of("FIGURE", 1, "REVIEW", 0, "BLOCKING", 1).entrySet()) {
            var filtered = data(mvc.perform(get(versionUrl + "/knowledge-chunks").session(admin)
                    .param("qualityStatus", filter.getKey())).andExpect(status().isOk()));
            assertThat(filtered.at("/total").intValue()).isEqualTo(filter.getValue());
        }
        String figureChunkId = warningList.at("/items/0/chunkId").asString();
        String assetId = warningList.at("/items/0/assetId").asString();
        assertThat(warningList.at("/items/0/autoClassified").booleanValue()).isTrue();
        mvc.perform(get(versionUrl + "/assets/" + assetId).session(admin))
                .andExpect(status().isOk()).andExpect(content().contentType("image/png"));
        // 发布前学生不可访问资料图片资产
        mvc.perform(get("/api/v1/courses/" + course + "/document-assets/" + assetId).session(student))
                .andExpect(status().isNotFound());

        // 存在 ERROR 切片时，一键审核发布应被拦截返回 422
        int revBefore = data(mvc.perform(get(versionUrl).session(admin)).andExpect(status().isOk())).at("/revision").intValue();
        batchReviewAt(admin, versionUrl + "/approve-and-publish", "v8-blocked-err",
                Map.of("expectedRevision", revBefore)).andExpect(status().isUnprocessableEntity());

        // 停用 ERROR 切片后执行一键审核并自动触发索引构建与就绪自动发布
        var errorList = data(mvc.perform(get(versionUrl + "/knowledge-chunks").session(admin)
                        .param("qualityStatus", "ERROR")).andExpect(status().isOk()));
        String errorChunkId = errorList.at("/items/0/chunkId").asString();
        batchReviewAt(admin, "/api/v1/admin/courses/" + course + "/knowledge-chunks/" + errorChunkId + "/disable",
                "v8-disable-err", Map.of("expectedRevision", 1)).andExpect(status().isOk());

        int revAfterDisable = data(mvc.perform(get(versionUrl).session(admin)).andExpect(status().isOk())).at("/revision").intValue();
        var indexJob = data(batchReviewAt(admin, versionUrl + "/approve-and-publish", "v8-quick-pub",
                Map.of("expectedRevision", revAfterDisable)).andExpect(status().isAccepted()));
        String indexJobId = indexJob.at("/jobId").asString();
        int revIndexing = data(mvc.perform(get(versionUrl).session(admin)).andExpect(status().isOk())).at("/revision").intValue();
        String indexLease = indexLease(course, verId, indexJobId, 1, revIndexing);
        String internalIdx = "/internal/v1/document-jobs/" + indexJobId + "/attempts/1";
        var manifest = data(mvc.perform(get(internalIdx + "/index-input")
                        .header("Authorization", "Bearer " + app.getInternalAuth().getInboundToken())
                        .header("X-Job-Lease", indexLease)).andExpect(status().isOk()));
        Map<String, Object> indexResultPayload = Map.of(
                "versionId", verId, "expectedRevision", revIndexing, "outcome", "SUCCEEDED",
                "indexCoverage", Map.of(
                        "manifestDigest", manifest.at("/digest").asString(),
                        "embeddingModel", "text-embedding-v4", "dimensions", 1024,
                        "vectorChunkIds", List.of(figureChunkId), "bm25ChunkIds", List.of(figureChunkId)));
        completeIndex(internalIdx + "/result", indexLease, indexResultPayload).andExpect(status().isOk());

        // 一键发布回调幂等重放必须返回 200（不再因 candidate=false 触发 409）
        completeIndex(internalIdx + "/result", indexLease, indexResultPayload)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("SUCCEEDED"));

        // 验证两路就绪后已自动切换正式版本，且学生端可受权读取该图示资产与资料所属章节标题
        mvc.perform(get(versionUrl).session(admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.isCurrentVersion").value(true))
                .andExpect(jsonPath("$.data.autoPublishOnIndexReady").value(false));
        mvc.perform(get("/api/v1/courses/" + course + "/documents").session(student))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].chapterTitle").value("线性表"));
        mvc.perform(get("/api/v1/courses/" + course + "/document-assets/" + assetId).session(student))
                .andExpect(status().isOk()).andExpect(content().contentType("image/png"));
    }

    /** 验证跨资料切片查询、新候选版本重建（保留原正式版）、下架原因及校验字段明细。 */
    private void verifyCrossDocumentChunksAndVersionRebuild(MockHttpSession admin, long course,
                                                            String documentPath, String publishedVersionId) throws Exception {
        String courseChunks = "/api/v1/admin/courses/" + course + "/knowledge-chunks";
        mvc.perform(get(courseChunks).session(admin).param("status", "APPROVED").param("keyword", "核对原页"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.items[0].versionId").value(publishedVersionId));

        // 触发字段校验失败，确认全局异常处理器返回标准 fieldErrors 明细
        mvc.perform(post("/api/v1/admin/courses").session(admin).header("X-CSRF-Token", csrf(admin))
                        .contentType("application/json").content(json.writeValueAsBytes(Map.of("title", ""))))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("title"));

        // 对已发布资料执行 REINDEX，确认生成 v2 候选并复制切片，且原正式版本仍保持生效
        String versionsUrl = documentPath + "/versions";
        String reindexMeta = json.writeValueAsString(Map.of(
                "mode", "REINDEX", "baseVersionId", Long.parseLong(publishedVersionId)));
        var reindex = data(mvc.perform(multipart(versionsUrl).file(part("metadata", reindexMeta))
                        .session(admin).header("X-CSRF-Token", csrf(admin)).header("Idempotency-Key", "ver-reindex-1"))
                .andExpect(status().isCreated()));
        assertThat(reindex.at("/versionNo").intValue()).isEqualTo(2);
        assertThat(reindex.at("/isCurrentVersion").booleanValue()).isFalse();
        assertThat(reindex.at("/reviewStatus").asString()).isEqualTo("PENDING_REVIEW");
        // 幂等重放应返回同一版本
        var replayed = data(mvc.perform(multipart(versionsUrl).file(part("metadata", reindexMeta))
                        .session(admin).header("X-CSRF-Token", csrf(admin)).header("Idempotency-Key", "ver-reindex-1"))
                .andExpect(status().isCreated()));
        assertThat(replayed).isEqualTo(reindex);
        // 原正式版本保持为当前发布版本，且 publishedOnly=true 仅返回当前生效版本的已审核启用切片
        mvc.perform(get(documentPath).session(admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.document.currentVersionId").value(publishedVersionId));
        assertThat(db.queryForObject("SELECT COUNT(*) FROM knowledge_chunk WHERE document_version_id=?",
                Integer.class, reindex.at("/versionId").asString())).isEqualTo(1);
        mvc.perform(get(courseChunks).session(admin).param("keyword", "核对原页"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(2));
        mvc.perform(get(courseChunks).session(admin).param("publishedOnly", "true").param("keyword", "核对原页"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.items[0].versionId").value(publishedVersionId));

        // 执行 REPLACE_FILE，确认返回 202 并创建 v3 的 PARSE 后台任务，且仍不破坏原正式版本
        String replaceMeta = json.writeValueAsString(Map.of("mode", "REPLACE_FILE", "title", "修订版讲义"));
        var replaced = data(upload(versionsUrl, admin, "ver-replace-1", replaceMeta).andExpect(status().isAccepted()));
        assertThat(replaced.at("/job/jobType").asString()).isEqualTo("PARSE");
        mvc.perform(get(documentPath).session(admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.document.currentVersionId").value(publishedVersionId))
                .andExpect(jsonPath("$.data.versions[0].versionNo").value(3));

        // 测试带可选 reason 的资料下架
        int publishedRevision = data(mvc.perform(get(documentPath + "/versions/" + publishedVersionId).session(admin))
                .andExpect(status().isOk())).at("/revision").intValue();
        batchReviewAt(admin, documentPath + "/unpublish", "doc-unpublish-reason",
                Map.of("expectedRevision", publishedRevision, "reason", "内容修订暂下架"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.isCurrentVersion").value(false));
        assertThat(db.queryForObject("SELECT review_note FROM document_version WHERE id=?",
                String.class, publishedVersionId)).isEqualTo("内容修订暂下架");

        // 验证超期 INDEX 任务在版本 revision 已偏离 expected_revision 时仍可释放 RUNNING 槽位，避免全局死锁
        long lockCourse = course();
        String lockDocPath = "/api/v1/admin/courses/" + lockCourse + "/documents";
        var lockUpload = data(upload(lockDocPath, admin, UUID.randomUUID().toString(),
                "{\"title\":\"超时锁测试\",\"sourceNote\":\"自编\",\"licenseNote\":\"测试\",\"allowedScope\":{\"localDemoUse\":true}}")
                .andExpect(status().isAccepted()));
        String lockVerId = lockUpload.at("/versionId").asString();
        db.update("UPDATE document_version SET revision = 5, index_status = 'BUILDING' WHERE id = ?", lockVerId);
        db.update("""
                INSERT INTO document_job(course_id, document_version_id, job_type, status, attempt_no, expected_revision, lease_expires_at)
                VALUES (?, ?, 'INDEX', 'RUNNING', 1, 2, DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 5 MINUTE))
                """, lockCourse, lockVerId);
        documentJobs.releaseExpiredJobs();
        assertThat(db.queryForObject("""
                SELECT status FROM document_job WHERE document_version_id = ? AND job_type = 'INDEX'
                """, String.class, lockVerId)).isEqualTo("FAILED");
    }

    /** 为集成测试中的索引尝试写入有效租期并签发对应凭据。 */
    private String indexLease(long course, String version, String job, int attempt, int revision) throws Exception {
        Instant expiry = Instant.now().plusSeconds(120).truncatedTo(ChronoUnit.MILLIS);
        db.update("UPDATE document_job SET status='RUNNING',lease_expires_at=? WHERE id=?",
                LocalDateTime.ofInstant(expiry, ZoneOffset.UTC), job);
        return leaseToken(course, version, job, expiry, attempt, revision);
    }

    /** 提交带有任务租约的 JSON 索引结果。 */
    private ResultActions completeIndex(String path, String lease, Map<String, ?> body) throws Exception {
        return mvc.perform(put(path).header("Authorization", "Bearer " + app.getInternalAuth().getInboundToken())
                .header("X-Job-Lease", lease).contentType("application/json").content(json.writeValueAsBytes(body)));
    }

    /** 验证批量通过可统一归属，修订冲突整批回滚，重复请求只应用一次。 */
    private void verifyBatchReview(MockHttpSession admin, long course, String path, String first) throws Exception {
        var manual = data(mvc.perform(post(path).session(admin).header("X-CSRF-Token", csrf(admin))
                .contentType("application/json").content(json.writeValueAsBytes(Map.of(
                        "title", "图示候选", "kind", "FIGURE", "content", "节点从头部连接到尾部",
                        "pdfPageFrom", 1, "pdfPageTo", 1)))).andExpect(status().isCreated()));
        String second = manual.at("/chunkId").asString();
        db.update("INSERT INTO chapter(course_id,title) VALUES (?, '线性表')", course);
        long chapter = db.queryForObject("SELECT id FROM chapter WHERE course_id=?", Long.class, course);
        db.update("INSERT INTO knowledge_point(course_id,chapter_id,title) VALUES (?, ?, '链表')", course, chapter);
        long point = db.queryForObject("SELECT id FROM knowledge_point WHERE chapter_id=?", Long.class, chapter);
        var firstItem = Map.of("chunkId", first, "expectedRevision", 2);
        batchReview(admin, path, "stale", Map.of("decision", "APPROVE", "chapterId", chapter, "knowledgePointId", point,
                "items", List.of(firstItem, Map.of("chunkId", second, "expectedRevision", 99))))
                .andExpect(status().isConflict());
        assertThat(db.queryForList("SELECT review_status FROM knowledge_chunk WHERE id IN (?,?)", String.class,
                first, second)).containsExactlyInAnyOrder("PENDING_REVIEW", "PENDING_REVIEW");

        var body = Map.of("decision", "APPROVE", "chapterId", chapter, "knowledgePointId", point,
                "items", List.of(firstItem, Map.of("chunkId", second, "expectedRevision", 1)));
        batchReview(admin, path, "approve", body).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.updatedCount").value(2));
        batchReview(admin, path, "approve", body).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.updatedCount").value(2));
        assertThat(db.queryForList("""
                SELECT knowledge_point_id FROM knowledge_chunk WHERE id IN (?,?) AND review_status='APPROVED'
                """, Long.class, first, second)).containsExactly(point, point);
        batchReview(admin, path, "disable", Map.of("decision", "DISABLE",
                "items", List.of(Map.of("chunkId", second, "expectedRevision", 2))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.updatedCount").value(1));
        assertThat(db.queryForObject("SELECT is_enabled FROM knowledge_chunk WHERE id=?", Boolean.class, second)).isFalse();
    }

    /** 验证多格式资料上传（PPTX/MD/伪造文件拒绝）、后台转码预览 PDF 回调与 HTTP Range 206/416 分片输出。 */
    @Test
    void multiFormatUploadPreviewCallbackAndHttpRangeWork() throws Exception {
        var admin = signIn("ADMIN");
        long course = course();
        String path = "/api/v1/admin/courses/" + course + "/documents";
        String metadata = """
                {"title":"数据结构课件","sourceNote":"自编 PPTX","licenseNote":"本地教学使用",
                 "allowedScope":{"localDemoUse":true,"studentPreviewAllowed":true}}
                """;

        // 1. 伪造 ZIP 后缀或可执行文件内容应被魔数与 OOXML 结构检查拒收
        mvc.perform(multipart(path)
                        .file(new MockMultipartFile("file", "bad.pptx", "application/octet-stream", "NOT-A-ZIP".getBytes(StandardCharsets.UTF_8)))
                        .file(part("metadata", metadata))
                        .session(admin).header("X-CSRF-Token", csrf(admin)).header("Idempotency-Key", UUID.randomUUID().toString()))
                .andExpect(status().isUnsupportedMediaType());

        // 2. 上传最小合法 PPTX（含 ppt/presentation.xml）
        var zipOut = new java.io.ByteArrayOutputStream();
        try (var zos = new java.util.zip.ZipOutputStream(zipOut)) {
            zos.putNextEntry(new java.util.zip.ZipEntry("ppt/presentation.xml"));
            zos.write("<p:presentation/>".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        var pptxUpload = data(mvc.perform(multipart(path)
                        .file(new MockMultipartFile("file", "slides.pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation", zipOut.toByteArray()))
                        .file(part("metadata", metadata))
                        .session(admin).header("X-CSRF-Token", csrf(admin)).header("Idempotency-Key", UUID.randomUUID().toString()))
                .andExpect(status().isAccepted()));
        String docId = pptxUpload.at("/documentId").asString();
        String verId = pptxUpload.at("/versionId").asString();
        String jobId = pptxUpload.at("/job/jobId").asString();
        String verUrl = path + "/" + docId + "/versions/" + verId;

        mvc.perform(get(verUrl).session(admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sourceFormat").value("PPTX"))
                .andExpect(jsonPath("$.data.previewType").value("PDF"))
                .andExpect(jsonPath("$.data.previewReady").value(false));

        // 尚未完成 Office 转 PDF 时访问 /preview 返回 409
        mvc.perform(get(verUrl + "/preview").session(admin))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PREVIEW_NOT_READY"));

        // 3. 模拟 FastAPI 回传解析页与转码后的预览 PDF
        var expiry = Instant.now().plusSeconds(120).truncatedTo(ChronoUnit.MILLIS);
        db.update("UPDATE document_job SET status='RUNNING', lease_expires_at=? WHERE id=?",
                LocalDateTime.ofInstant(expiry, ZoneOffset.UTC), jobId);
        String lease = leaseToken(course, verId, jobId, expiry);
        String internal = "/internal/v1/document-jobs/" + jobId + "/attempts/1";
        mvc.perform(get(internal + "/original")
                        .header("Authorization", "Bearer " + app.getInternalAuth().getInboundToken())
                        .header("X-Job-Lease", lease))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Source-Format", "PPTX"));

        byte[] previewBytes = "%PDF-1.7\n1 0 obj\n<< /Type /Catalog >>\nendobj\n".getBytes(StandardCharsets.US_ASCII);
        String pages = json.writeValueAsString(List.of(Map.of("pdfPage", 1, "text", "第一章 线性表课件内容", "warnings", List.of())));
        mvc.perform(multipart(org.springframework.http.HttpMethod.PUT, internal + "/result")
                        .file(part("metadata", json.writeValueAsString(Map.of("versionId", verId, "expectedRevision", 1, "outcome", "SUCCEEDED"))))
                        .file(part("pages", pages))
                        .file(new MockMultipartFile("previewPdf", "preview.pdf", "application/pdf", previewBytes))
                        .header("Authorization", "Bearer " + app.getInternalAuth().getInboundToken())
                        .header("X-Job-Lease", lease))
                .andExpect(status().isOk());

        mvc.perform(get(verUrl).session(admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.previewReady").value(true));

        // 4. 验证 HTTP Range 206 部分读取与 416 越界保护
        var partial = mvc.perform(get(verUrl + "/preview").session(admin).header("Range", "bytes=0-9"))
                .andExpect(status().isPartialContent())
                .andExpect(header().string("Accept-Ranges", "bytes"))
                .andExpect(content().contentType("application/pdf"))
                .andReturn();
        assertThat(partial.getResponse().getContentAsByteArray()).isEqualTo("%PDF-1.7\n1".getBytes(StandardCharsets.US_ASCII));

        mvc.perform(get(verUrl + "/preview").session(admin).header("Range", "bytes=99999-"))
                .andExpect(status().isRequestedRangeNotSatisfiable());

        // 5. 上传 Markdown 文档无需转码即可预览
        String mdMeta = """
                {"title":"课前导学讲义","sourceNote":"自编笔记","licenseNote":"本地教学",
                 "allowedScope":{"localDemoUse":true,"studentPreviewAllowed":true}}
                """;
        var mdUpload = data(mvc.perform(multipart(path)
                        .file(new MockMultipartFile("file", "guide.md", "text/markdown", "# 课程导学\n\n栈与队列要点".getBytes(StandardCharsets.UTF_8)))
                        .file(part("metadata", mdMeta))
                        .session(admin).header("X-CSRF-Token", csrf(admin)).header("Idempotency-Key", UUID.randomUUID().toString()))
                .andExpect(status().isAccepted()));
        mvc.perform(get(path + "/" + mdUpload.at("/documentId").asString() + "/versions/" + mdUpload.at("/versionId").asString()).session(admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sourceFormat").value("MD"))
                .andExpect(jsonPath("$.data.previewType").value("MARKDOWN"))
                .andExpect(jsonPath("$.data.previewReady").value(true))
                .andExpect(jsonPath("$.data.markdownReady").value(true));
    }

    /** 验证标准 Markdown 转换（授权校验、回调落盘 DOCMIND 资产）、在线审校保存与跨页图文合一切分闭环。 */
    @Test
    void markdownConvertEditAndChunkFromMarkdownWork() throws Exception {
        var admin = signIn("ADMIN");
        long course = course();
        String path = "/api/v1/admin/courses/" + course + "/documents";

        // 1. 未开启第三方文本处理授权时禁止发起 DocMind 转换任务
        var noAuthUpload = data(upload(path, admin, UUID.randomUUID().toString(),
                "{\"title\":\"仅本地PDF\",\"sourceNote\":\"自编\",\"licenseNote\":\"测试\",\"allowedScope\":{\"localDemoUse\":true}}")
                .andExpect(status().isAccepted()));
        String noAuthDoc = noAuthUpload.at("/documentId").asString();
        String noAuthVer = noAuthUpload.at("/versionId").asString();
        String noAuthJob = noAuthUpload.at("/job/jobId").asString();
        var expiry = Instant.now().plusSeconds(120).truncatedTo(ChronoUnit.MILLIS);
        db.update("UPDATE document_job SET status='RUNNING', lease_expires_at=? WHERE id=?",
                LocalDateTime.ofInstant(expiry, ZoneOffset.UTC), noAuthJob);
        String threePages = json.writeValueAsString(List.of(
                Map.of("pdfPage", 1, "text", "封面", "warnings", List.of()),
                Map.of("pdfPage", 2, "text", "第二页正文", "warnings", List.of()),
                Map.of("pdfPage", 3, "text", "第三页正文", "warnings", List.of())));
        complete("/internal/v1/document-jobs/" + noAuthJob + "/attempts/1", noAuthVer,
                leaseToken(course, noAuthVer, noAuthJob, expiry), threePages).andExpect(status().isOk());

        mvc.perform(post(path + "/" + noAuthDoc + "/versions/" + noAuthVer + "/markdown-jobs")
                        .session(admin).header("X-CSRF-Token", csrf(admin))
                        .header("Idempotency-Key", "md-deny-1")
                        .contentType("application/json")
                        .content(json.writeValueAsBytes(Map.of("expectedRevision", 1))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("EXTERNAL_TEXT_NOT_ALLOWED"));

        // 2. 开启文本与图片授权并限定入库页范围（2..3），验证 CONVERT_MD 派发与回调落盘 DOCMIND 图片资产
        String authMeta = """
                {"title":"数据结构讲义","sourceNote":"教材","licenseNote":"课程演示",
                 "ingestPageFrom":2,"ingestPageTo":3,
                 "allowedScope":{"localDemoUse":true,"studentPreviewAllowed":true,
                                 "externalTextProcessingAllowed":true,"externalImageProcessingAllowed":true}}
                """;
        var docUpload = data(upload(path, admin, UUID.randomUUID().toString(), authMeta).andExpect(status().isAccepted()));
        String docId = docUpload.at("/documentId").asString();
        String verId = docUpload.at("/versionId").asString();
        String parseJobId = docUpload.at("/job/jobId").asString();
        String verUrl = path + "/" + docId + "/versions/" + verId;
        db.update("UPDATE document_job SET status='RUNNING', lease_expires_at=? WHERE id=?",
                LocalDateTime.ofInstant(expiry, ZoneOffset.UTC), parseJobId);
        complete("/internal/v1/document-jobs/" + parseJobId + "/attempts/1", verId,
                leaseToken(course, verId, parseJobId, expiry), threePages).andExpect(status().isOk());

        byte[] convBody = json.writeValueAsBytes(Map.of("skipBlankPages", false, "expectedRevision", 1));
        var mdJob = data(mvc.perform(post(verUrl + "/markdown-jobs").session(admin).header("X-CSRF-Token", csrf(admin))
                        .header("Idempotency-Key", "md-conv-1").contentType("application/json").content(convBody))
                .andExpect(status().isAccepted()));
        assertThat(mdJob.at("/jobType").asString()).isEqualTo("CONVERT_MD");
        assertThat(data(mvc.perform(post(verUrl + "/markdown-jobs").session(admin).header("X-CSRF-Token", csrf(admin))
                        .header("Idempotency-Key", "md-conv-1").contentType("application/json").content(convBody))
                .andExpect(status().isAccepted()))).isEqualTo(mdJob);

        String mdJobId = mdJob.at("/jobId").asString();
        db.update("UPDATE document_job SET status='RUNNING', lease_expires_at=? WHERE id=?",
                LocalDateTime.ofInstant(expiry, ZoneOffset.UTC), mdJobId);
        String mdLease = leaseToken(course, verId, mdJobId, expiry, 1, 1);
        String mdInternal = "/internal/v1/document-jobs/" + mdJobId + "/attempts/1";
        mvc.perform(get(mdInternal + "/input")
                        .header("Authorization", "Bearer " + app.getInternalAuth().getInboundToken())
                        .header("X-Job-Lease", mdLease))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.jobType").value("CONVERT_MD"))
                .andExpect(jsonPath("$.data.pdfPageFrom").value(2))
                .andExpect(jsonPath("$.data.pdfPageTo").value(3))
                .andExpect(jsonPath("$.data.skipBlankPages").value(false))
                .andExpect(jsonPath("$.data.externalTextProcessingAllowed").value(true))
                .andExpect(jsonPath("$.data.externalImageProcessingAllowed").value(true));

        byte[] png1x1 = java.util.Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aF9sAAAAASUVORK5CYII=");
        String assetsJson = json.writeValueAsString(List.of(Map.of(
                "assetKey", "p2-fig-1",
                "assetType", "FIGURE",
                "pdfPage", 2,
                "captionText", "图3.14 循环队列",
                "extractSource", "DOCMIND",
                "mimeType", "image/png",
                "imageBase64", java.util.Base64.getEncoder().encodeToString(png1x1))));
        String mdDraft = "<!-- page: 2 -->\n## 3.4 队列\n\n![图3.14 循环队列](asset://p2-fig-1)\n\n<!-- page: 3 -->\n循环队列队满判断。";
        MockMultipartFile mdPart = new MockMultipartFile("markdown", "doc.md", "text/markdown", mdDraft.getBytes(StandardCharsets.UTF_8));
        MockMultipartFile mdMetaPart = part("metadata", json.writeValueAsString(Map.of(
                "versionId", verId, "expectedRevision", 1, "outcome", "SUCCEEDED")));

        mvc.perform(multipart(org.springframework.http.HttpMethod.PUT, mdInternal + "/result")
                        .file(mdMetaPart).file(mdPart).file(part("assets", assetsJson))
                        .header("Authorization", "Bearer " + app.getInternalAuth().getInboundToken())
                        .header("X-Job-Lease", mdLease))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("SUCCEEDED"));

        var mdView = data(mvc.perform(get(verUrl + "/markdown").session(admin)).andExpect(status().isOk()));
        assertThat(mdView.at("/markdownReady").booleanValue()).isTrue();
        assertThat(mdView.at("/content").asString()).contains("asset://p2-fig-1");
        assertThat(mdView.at("/assets/0/extractSource").asString()).isEqualTo("DOCMIND");
        String assetId = mdView.at("/assets/0/assetId").asString();
        mvc.perform(get(verUrl + "/assets/" + assetId).session(admin))
                .andExpect(status().isOk()).andExpect(content().contentType("image/png"));

        // 3. 在线编辑保存 Markdown 并省略页范围触发整篇切分（RECHUNK）
        String editedMd = "<!-- page: 2 -->\n## 3.4 循环队列（已审校）\n\n![图3.14 循环队列](asset://p2-fig-1)\n\n<!-- page: 3 -->\n队满条件：(rear + 1) % MAXQSIZE == front。";
        var updatedMd = data(mvc.perform(put(verUrl + "/markdown").session(admin).header("X-CSRF-Token", csrf(admin))
                        .contentType("application/json")
                        .content(json.writeValueAsBytes(Map.of("content", editedMd, "expectedRevision", 1))))
                .andExpect(status().isOk()));
        assertThat(updatedMd.at("/revision").intValue()).isEqualTo(2);

        var chunkJob = data(mvc.perform(post(verUrl + "/chunk-jobs").session(admin).header("X-CSRF-Token", csrf(admin))
                        .header("Idempotency-Key", "md-rechunk-1")
                        .contentType("application/json")
                        .content(json.writeValueAsBytes(Map.of("expectedRevision", 2))))
                .andExpect(status().isAccepted()));
        String chunkJobId = chunkJob.at("/jobId").asString();
        db.update("UPDATE document_job SET status='RUNNING', lease_expires_at=? WHERE id=?",
                LocalDateTime.ofInstant(expiry, ZoneOffset.UTC), chunkJobId);
        String chunkLease = leaseToken(course, verId, chunkJobId, expiry, 1, 2);
        String chunkInternal = "/internal/v1/document-jobs/" + chunkJobId + "/attempts/1";

        mvc.perform(get(chunkInternal + "/input")
                        .header("Authorization", "Bearer " + app.getInternalAuth().getInboundToken())
                        .header("X-Job-Lease", chunkLease))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.markdownReady").value(true))
                .andExpect(jsonPath("$.data.pdfPageFrom").value(2))
                .andExpect(jsonPath("$.data.pdfPageTo").value(3));
        mvc.perform(get(chunkInternal + "/markdown")
                        .header("Authorization", "Bearer " + app.getInternalAuth().getInboundToken())
                        .header("X-Job-Lease", chunkLease))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("已审校")));

        String chunkEntries = json.writeValueAsString(List.of(Map.of(
                "pdfPage", 2,
                "pdfPageTo", 3,
                "ordinal", 1,
                "title", "3.4 循环队列（已审校）",
                "content", "正文含示意图 ![图3.14 循环队列](asset://p2-fig-1)\n队满条件：(rear + 1) % MAXQSIZE == front。",
                "kind", "TEXT",
                "assetKey", "p2-fig-1",
                "qualityStatus", "PASS",
                "qualityFlags", List.of())));
        mvc.perform(multipart(org.springframework.http.HttpMethod.PUT, chunkInternal + "/result")
                        .file(part("metadata", json.writeValueAsString(Map.of("versionId", verId, "expectedRevision", 2, "outcome", "SUCCEEDED"))))
                        .file(part("chunks", chunkEntries))
                        .header("Authorization", "Bearer " + app.getInternalAuth().getInboundToken())
                        .header("X-Job-Lease", chunkLease))
                .andExpect(status().isOk());

        mvc.perform(get(verUrl + "/knowledge-chunks").session(admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].pdfPageFrom").value(2))
                .andExpect(jsonPath("$.data.items[0].pdfPageTo").value(3))
                .andExpect(jsonPath("$.data.items[0].kind").value("TEXT"))
                .andExpect(jsonPath("$.data.items[0].assetId").value(assetId));
    }

    /** 按当前管理员会话与请求键提交批量审核。 */
    private ResultActions batchReview(MockHttpSession admin, String path, String key, Map<String, ?> body)
            throws Exception {
        return batchReviewAt(admin, path + "/batch-review", key, body);
    }

    /** 通过当前管理员会话向指定路径提交带幂等键的 JSON。 */
    private ResultActions batchReviewAt(MockHttpSession admin, String path, String key, Map<String, ?> body) throws Exception {
        return mvc.perform(post(path).session(admin).header("X-CSRF-Token", csrf(admin))
                .header("Idempotency-Key", key).contentType("application/json").content(json.writeValueAsBytes(body)));
    }

    /** 提交带租约和页码的正文候选结果。 */
    private ResultActions completeChunks(String base, String version, String token, String entries) throws Exception {
        MockMultipartHttpServletRequestBuilder request = multipart(org.springframework.http.HttpMethod.PUT, base + "/result");
        var metadata = part("metadata", json.writeValueAsString(Map.of(
                "versionId", version, "expectedRevision", 1, "outcome", "SUCCEEDED")));
        return mvc.perform(request.file(metadata).file(part("chunks", entries))
                .header("Authorization", "Bearer " + app.getInternalAuth().getInboundToken()).header("X-Job-Lease", token));
    }

    /** 创建本次测试独立使用的课程。 */
    private long course() {
        String code = UUID.randomUUID().toString();
        db.update("INSERT INTO course(course_code, title) VALUES (?, '资料测试')", code);
        return db.queryForObject("SELECT id FROM course WHERE course_code=?", Long.class, code);
    }

    /** 在回滚事务中创建并登录指定角色的临时账号。 */
    private MockHttpSession signIn(String role) throws Exception {
        String name = "test-" + UUID.randomUUID();
        String password = UUID.randomUUID().toString();
        db.update("INSERT INTO app_user(login_name, display_name, role, password_hash) VALUES (?, ?, ?, ?)",
                name, role, role, passwords.encode(password));
        var session = new MockHttpSession();
        mvc.perform(post("/api/v1/auth/login").session(session).header("X-CSRF-Token", csrf(session))
                .contentType("application/json").content(json.writeValueAsBytes(Map.of("loginName", name, "password", password))))
                .andExpect(status().isOk());
        return session;
    }

    /** 构造带独立文件和 JSON 部件的上传请求。 */
    private ResultActions upload(String path, MockHttpSession session, String key, String metadata) throws Exception {
        return mvc.perform(multipart(path)
                .file(new MockMultipartFile("file", "test.pdf", "application/pdf", "%PDF-1.7\n".getBytes(StandardCharsets.US_ASCII)))
                .file(part("metadata", metadata)).session(session)
                .header("X-CSRF-Token", csrf(session)).header("Idempotency-Key", key));
    }

    /** 用服务凭据和租约提交一份页级回调。 */
    private ResultActions complete(String base, String version, String token, String pages) throws Exception {
        MockMultipartHttpServletRequestBuilder request = multipart(org.springframework.http.HttpMethod.PUT, base + "/result");
        return mvc.perform(request.file(part("metadata", json.writeValueAsString(Map.of(
                        "versionId", version, "expectedRevision", 1, "outcome", "SUCCEEDED")))).file(part("pages", pages))
                .header("Authorization", "Bearer " + app.getInternalAuth().getInboundToken()).header("X-Job-Lease", token));
    }

    /** 为测试用回调生成绑定当前版本和到期时间的租约。 */
    private String leaseToken(long course, String version, String job, Instant expiry) throws Exception {
        return leaseToken(course, version, job, expiry, 1, 1);
    }

    /** 使用当前尝试号和版本修订号模拟业务服务的内部签名。 */
    private String leaseToken(long course, String version, String job, Instant expiry, int attempt, int revision) throws Exception {
        String value = "document-job:" + job + ":" + course + ":" + version + ":" + attempt + ":" + revision + ":" + expiry.toEpochMilli();
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(app.getAi().getOutboundToken().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(value.getBytes(StandardCharsets.UTF_8)));
    }

    /** 获取该模拟浏览器会话的 CSRF 令牌。 */
    private String csrf(MockHttpSession session) throws Exception {
        return data(mvc.perform(get("/api/v1/auth/csrf").session(session)).andExpect(status().isOk()))
                .at("/csrfToken").asString();
    }

    /** 读取 JSON 成功响应中的业务数据。 */
    private JsonNode data(ResultActions response) throws Exception {
        return json.readTree(response.andReturn().getResponse().getContentAsByteArray()).at("/data");
    }

    /** 生成带正确内容类型的 JSON 上传部件。 */
    private static MockMultipartFile part(String name, String value) {
        return new MockMultipartFile(name, name + ".json", "application/json", value.getBytes(StandardCharsets.UTF_8));
    }
}

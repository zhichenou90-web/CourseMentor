package com.example.backend.module.rag;

import com.example.backend.config.AppProperties;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 提供受课程与有效发布版本严格约束的检索范围查询、语料读取、证据复核与图示读取服务。 */
@Service
public class RagEvidenceService {
    private static final int MAX_CHUNKS_PAGE = 500;
    private final JdbcTemplate db;
    private final Path storageRoot;

    /** 注入数据源与本地受控数据根目录配置。 */
    public RagEvidenceService(JdbcTemplate db, AppProperties properties) {
        this.db = db;
        this.storageRoot = Path.of(properties.getStorage().getDataRoot()).toAbsolutePath().normalize();
    }

    /** 校验课程存在（学生入口额外要求课程已发布）并校验可选章节与知识点同属该课程。 */
    public void validateCourseFilter(long courseId, Long chapterId, Long knowledgePointId, boolean requirePublishedCourse) {
        var statuses = db.queryForList("SELECT status FROM course WHERE id = ?", String.class, courseId);
        if (statuses.isEmpty()) throw RagError.notFound();
        if (requirePublishedCourse && !"PUBLISHED".equals(statuses.get(0))) {
            throw new RagError(HttpStatus.CONFLICT, "COURSE_UNAVAILABLE", "该课程当前不可访问。");
        }
        if (chapterId != null) {
            boolean exists = !db.queryForList("SELECT id FROM chapter WHERE course_id = ? AND id = ?",
                    Long.class, courseId, chapterId).isEmpty();
            if (!exists) {
                throw new RagError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_FILTER", "所选章节不属于当前课程。");
            }
        }
        if (knowledgePointId != null) {
            if (chapterId != null) {
                boolean exists = !db.queryForList("""
                        SELECT id FROM knowledge_point WHERE course_id = ? AND chapter_id = ? AND id = ?
                        """, Long.class, courseId, chapterId, knowledgePointId).isEmpty();
                if (!exists) {
                    throw new RagError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_FILTER", "所选知识点不属于指定章节。");
                }
            } else {
                boolean exists = !db.queryForList("""
                        SELECT id FROM knowledge_point WHERE course_id = ? AND id = ?
                        """, Long.class, courseId, knowledgePointId).isEmpty();
                if (!exists) {
                    throw new RagError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_FILTER", "所选知识点不属于当前课程。");
                }
            }
        }
    }

    /** 计算当前课程已发布有效资料版本及确定性 scopeRevision，用于强制隔离两路检索。 */
    public RagData.RetrievalScope retrievalScope(long courseId, Long chapterId, Long knowledgePointId, boolean requirePublishedCourse) {
        validateCourseFilter(courseId, chapterId, knowledgePointId, requirePublishedCourse);
        List<RagData.PublishedVersion> versions = db.query("""
                SELECT d.id AS document_id, v.id AS version_id, v.title AS document_title,
                  v.external_text_processing_allowed, v.external_image_processing_allowed,
                  j.id AS job_id, j.attempt_no
                FROM course_document d
                JOIN document_version v ON v.course_id = d.course_id AND v.document_id = d.id AND v.id = d.current_version_id
                LEFT JOIN document_job j ON j.course_id = v.course_id AND j.document_version_id = v.id
                  AND j.job_type = 'INDEX' AND j.status = 'SUCCEEDED'
                WHERE d.course_id = ? AND d.availability_status = 'ACTIVE'
                  AND v.review_status = 'APPROVED' AND v.index_status = 'READY'
                ORDER BY d.id, v.id
                """, (rs, n) -> {
            Long jobId = rs.getObject("job_id", Long.class);
            Integer attempt = rs.getObject("attempt_no", Integer.class);
            String buildId = (jobId != null && attempt != null) ? jobId + "-" + attempt : null;
            return new RagData.PublishedVersion(
                    rs.getString("document_id"),
                    rs.getString("version_id"),
                    rs.getString("document_title"),
                    buildId,
                    rs.getBoolean("external_text_processing_allowed"),
                    rs.getBoolean("external_image_processing_allowed")
            );
        }, courseId);

        String revision = computeScopeRevision(courseId, chapterId, knowledgePointId, versions);
        return new RagData.RetrievalScope(
                Long.toString(courseId),
                revision,
                versions,
                chapterId == null ? null : Long.toString(chapterId),
                knowledgePointId == null ? null : Long.toString(knowledgePointId)
        );
    }

    /** 按游标分页读取当前有效范围内的已审核启用切片，供 FastAPI 构建同版 BM25 语料。 */
    public RagData.RetrievalChunksPage retrievalChunks(
            ExecutionRegistry.Record exec,
            String expectedScopeRevision,
            Long cursor,
            int limit
    ) {
        return retrievalChunks(exec, exec.chapterId(), expectedScopeRevision, cursor, limit);
    }

    /** 按显式有效章节过滤与游标分页读取当前有效范围内的已审核启用切片，确保与 scopeRevision 口径一致。 */
    public RagData.RetrievalChunksPage retrievalChunks(
            ExecutionRegistry.Record exec,
            Long effectiveChapterId,
            String expectedScopeRevision,
            Long cursor,
            int limit
    ) {
        boolean studentEntry = !"ADMIN".equals(exec.actorRole());
        RagData.RetrievalScope current = retrievalScope(exec.courseId(), effectiveChapterId, exec.knowledgePointId(), studentEntry);
        if (!current.scopeRevision().equals(expectedScopeRevision)) {
            throw new RagError(HttpStatus.CONFLICT, "SCOPE_CHANGED", "当前课程检索范围已变化，请重新读取有效范围。");
        }
        int pageLimit = Math.max(1, Math.min(limit, MAX_CHUNKS_PAGE));
        if (current.publishedVersions().isEmpty()) {
            return new RagData.RetrievalChunksPage(List.of(), null, current.scopeRevision());
        }
        long afterId = cursor == null ? 0L : Math.max(0L, cursor);
        List<RagData.RetrievalChunkItem> rows = db.query("""
                SELECT k.id, v.document_id, k.document_version_id, k.chapter_id, k.knowledge_point_id,
                  k.title, k.kind, k.content, k.pdf_page_from, k.pdf_page_to, k.printed_page_label, k.asset_id
                FROM knowledge_chunk k
                JOIN document_version v ON v.id = k.document_version_id AND v.course_id = k.course_id
                JOIN course_document d ON d.id = v.document_id AND d.course_id = v.course_id AND d.current_version_id = v.id
                WHERE k.course_id = ? AND d.availability_status = 'ACTIVE'
                  AND v.review_status = 'APPROVED' AND v.index_status = 'READY'
                  AND k.is_enabled = 1 AND k.review_status = 'APPROVED'
                  AND (? IS NULL OR k.chapter_id = ?)
                  AND (? IS NULL OR k.knowledge_point_id = ?)
                  AND k.id > ?
                ORDER BY k.id
                LIMIT ?
                """, (rs, n) -> new RagData.RetrievalChunkItem(
                rs.getString("id"),
                rs.getString("document_id"),
                rs.getString("document_version_id"),
                rs.getString("chapter_id"),
                rs.getString("knowledge_point_id"),
                rs.getString("title"),
                rs.getString("kind"),
                rs.getString("content"),
                rs.getInt("pdf_page_from"),
                rs.getInt("pdf_page_to"),
                rs.getString("printed_page_label"),
                rs.getString("asset_id")
        ), exec.courseId(), effectiveChapterId, effectiveChapterId, exec.knowledgePointId(), exec.knowledgePointId(),
                afterId, pageLimit + 1);

        String nextCursor = null;
        if (rows.size() > pageLimit) {
            rows = rows.subList(0, pageLimit);
            nextCursor = rows.get(rows.size() - 1).chunkId();
        }
        return new RagData.RetrievalChunksPage(rows, nextCursor, current.scopeRevision());
    }

    /** 批量复核召回候选的课程归属、发布状态、切片可用性与授权标志，剔除失效或越权条目。 */
    public RagData.EvidenceResolutionResponse resolveEvidence(
            ExecutionRegistry.Record exec,
            RagData.EvidenceResolutionRequest request
    ) {
        boolean studentEntry = !"ADMIN".equals(exec.actorRole());
        RagData.RetrievalScope current = retrievalScope(exec.courseId(), exec.chapterId(), exec.knowledgePointId(), studentEntry);
        if (request.candidates().isEmpty()) {
            return new RagData.EvidenceResolutionResponse(List.of(), List.of(), current.scopeRevision());
        }

        List<Long> chunkIds = new ArrayList<>();
        for (var ref : request.candidates()) {
            try {
                chunkIds.add(Long.parseLong(ref.chunkId()));
            } catch (NumberFormatException ignored) {
                // 非法 ID 将在后续归入 excluded
            }
        }
        Map<String, DbChunkState> loaded = new LinkedHashMap<>();
        if (!chunkIds.isEmpty()) {
            String placeholders = String.join(",", java.util.Collections.nCopies(chunkIds.size(), "?"));
            List<Object> params = new ArrayList<>();
            params.add(exec.courseId());
            params.addAll(chunkIds);
            db.query("""
                    SELECT k.id AS chunk_id, k.document_version_id, k.chapter_id, k.knowledge_point_id,
                      k.title, k.kind, k.content, k.pdf_page_from, k.pdf_page_to, k.printed_page_label,
                      k.asset_id, k.is_enabled, k.review_status AS chunk_review,
                      v.document_id, v.title AS doc_title, v.source_format, v.review_status AS ver_review, v.index_status,
                      v.external_text_processing_allowed, v.external_image_processing_allowed, v.student_preview_allowed,
                      d.availability_status, d.current_version_id
                    FROM knowledge_chunk k
                    JOIN document_version v ON v.id = k.document_version_id AND v.course_id = k.course_id
                    JOIN course_document d ON d.id = v.document_id AND d.course_id = v.course_id
                    WHERE k.course_id = ? AND k.id IN (""" + placeholders + ")",
                    rs -> {
                        String fmt = rs.getString("source_format");
                        loaded.put(rs.getString("chunk_id"), new DbChunkState(
                                rs.getString("chunk_id"),
                                rs.getString("document_id"),
                                rs.getString("document_version_id"),
                                rs.getString("doc_title"),
                                rs.getString("chapter_id"),
                                rs.getString("knowledge_point_id"),
                                rs.getString("title"),
                                rs.getString("kind"),
                                rs.getString("content"),
                                rs.getInt("pdf_page_from"),
                                rs.getInt("pdf_page_to"),
                                rs.getString("printed_page_label"),
                                rs.getString("asset_id"),
                                rs.getBoolean("is_enabled"),
                                rs.getString("chunk_review"),
                                rs.getString("ver_review"),
                                rs.getString("index_status"),
                                rs.getString("availability_status"),
                                rs.getString("current_version_id"),
                                rs.getBoolean("external_text_processing_allowed"),
                                rs.getBoolean("external_image_processing_allowed"),
                                rs.getBoolean("student_preview_allowed"),
                                (fmt == null || fmt.isBlank()) ? "PDF" : fmt
                        ));
                    }, params.toArray());
        }

        List<RagData.ResolvedEvidence> evidence = new ArrayList<>();
        List<RagData.ExcludedCandidate> excluded = new ArrayList<>();
        for (var ref : request.candidates()) {
            DbChunkState row = loaded.get(ref.chunkId());
            if (row == null || !row.documentVersionId().equals(ref.versionId())) {
                excluded.add(new RagData.ExcludedCandidate(ref.versionId(), ref.chunkId(), "NOT_FOUND_OR_CROSS_COURSE"));
                continue;
            }
            if (!"ACTIVE".equals(row.availabilityStatus()) || !row.documentVersionId().equals(row.currentVersionId())
                    || !"APPROVED".equals(row.verReview()) || !"READY".equals(row.indexStatus())) {
                excluded.add(new RagData.ExcludedCandidate(ref.versionId(), ref.chunkId(), "VERSION_INACTIVE"));
                continue;
            }
            if (!row.enabled() || !"APPROVED".equals(row.chunkReview())) {
                excluded.add(new RagData.ExcludedCandidate(ref.versionId(), ref.chunkId(), "CHUNK_DISABLED"));
                continue;
            }
            if (exec.chapterId() != null && !Long.toString(exec.chapterId()).equals(row.chapterId())) {
                excluded.add(new RagData.ExcludedCandidate(ref.versionId(), ref.chunkId(), "OUT_OF_CHAPTER_FILTER"));
                continue;
            }
            if (exec.knowledgePointId() != null && !Long.toString(exec.knowledgePointId()).equals(row.knowledgePointId())) {
                excluded.add(new RagData.ExcludedCandidate(ref.versionId(), ref.chunkId(), "OUT_OF_KP_FILTER"));
                continue;
            }
            evidence.add(new RagData.ResolvedEvidence(
                    row.chunkId(), row.documentId(), row.documentVersionId(), row.docTitle(),
                    row.chapterId(), row.knowledgePointId(), row.title(), row.kind(), row.content(),
                    row.pdfPageFrom(), row.pdfPageTo(), row.printedPageLabel(), row.assetId(),
                    row.externalTextAllowed(), row.externalImageAllowed(), row.studentPreviewAllowed(),
                    row.sourceFormat()
            ));
        }
        return new RagData.EvidenceResolutionResponse(evidence, excluded, current.scopeRevision());
    }

    /** 按受控课程与当前有效发布版本查询覆盖指定物理页的已审核启用切片，供页级精准问答使用。 */
    public List<RagData.ResolvedEvidence> pageEvidence(ExecutionRegistry.Record exec, long versionId, int pdfPage) {
        if (versionId <= 0 || pdfPage < 1 || pdfPage > 500) {
            throw new RagError(HttpStatus.BAD_REQUEST, "INVALID_PAGE_FOCUS", "页级检索参数超出合法范围。");
        }
        boolean studentEntry = !"ADMIN".equals(exec.actorRole());
        validateCourseFilter(exec.courseId(), null, null, studentEntry);
        return db.query("""
                SELECT k.id AS chunk_id, v.document_id, k.document_version_id, v.title AS doc_title, v.source_format,
                  k.chapter_id, k.knowledge_point_id, k.title, k.kind, k.content,
                  k.pdf_page_from, k.pdf_page_to, k.printed_page_label, k.asset_id,
                  v.external_text_processing_allowed, v.external_image_processing_allowed, v.student_preview_allowed
                FROM knowledge_chunk k
                JOIN document_version v ON v.id = k.document_version_id AND v.course_id = k.course_id
                JOIN course_document d ON d.id = v.document_id AND d.course_id = v.course_id
                WHERE k.course_id = ?
                  AND k.document_version_id = ?
                  AND d.availability_status = 'ACTIVE'
                  AND d.current_version_id = v.id
                  AND v.review_status = 'APPROVED'
                  AND v.index_status = 'READY'
                  AND (? = 0 OR v.student_preview_allowed = 1)
                  AND k.is_enabled = 1
                  AND k.review_status = 'APPROVED'
                  AND k.pdf_page_from <= ?
                  AND k.pdf_page_to >= ?
                ORDER BY k.pdf_page_from ASC, k.chunk_no ASC, k.id ASC
                LIMIT 6
                """, (rs, n) -> {
                String fmt = rs.getString("source_format");
                return new RagData.ResolvedEvidence(
                        rs.getString("chunk_id"),
                        rs.getString("document_id"),
                        rs.getString("document_version_id"),
                        rs.getString("doc_title"),
                        rs.getString("chapter_id"),
                        rs.getString("knowledge_point_id"),
                        rs.getString("title"),
                        rs.getString("kind"),
                        rs.getString("content"),
                        rs.getInt("pdf_page_from"),
                        rs.getInt("pdf_page_to"),
                        rs.getString("printed_page_label"),
                        rs.getString("asset_id"),
                        rs.getBoolean("external_text_processing_allowed"),
                        rs.getBoolean("external_image_processing_allowed"),
                        rs.getBoolean("student_preview_allowed"),
                        (fmt == null || fmt.isBlank()) ? "PDF" : fmt
                );
        }, exec.courseId(), versionId, studentEntry ? 1 : 0, pdfPage, pdfPage);
    }

    /** 校验课程发布状态（非管理员入口）、有效切片归属、图片外发授权与当前发布版本状态，提供受控裁片。 */
    public ImageFile evidenceImage(ExecutionRegistry.Record exec, long assetId) {
        boolean requirePublishedCourse = !"ADMIN".equals(exec.actorRole());
        List<DbImageRow> rows = db.query("""
                SELECT a.file_key, v.external_image_processing_allowed
                FROM document_asset a
                JOIN course c ON c.id = a.course_id
                JOIN document_version v ON v.id = a.document_version_id AND v.course_id = a.course_id
                JOIN course_document d ON d.id = v.document_id AND d.course_id = v.course_id AND d.current_version_id = v.id
                WHERE a.course_id = ? AND a.id = ?
                  AND (? = 0 OR c.status = 'PUBLISHED')
                  AND d.availability_status = 'ACTIVE' AND v.review_status = 'APPROVED' AND v.index_status = 'READY'
                  AND EXISTS (
                    SELECT 1 FROM knowledge_chunk kc
                    WHERE kc.course_id = a.course_id
                      AND kc.document_version_id = v.id
                      AND kc.asset_id = a.id
                      AND kc.is_enabled = 1
                      AND kc.review_status = 'APPROVED'
                      AND (? IS NULL OR kc.chapter_id = ?)
                  )
                """, (rs, n) -> new DbImageRow(
                rs.getString("file_key"),
                rs.getBoolean("external_image_processing_allowed")
        ), exec.courseId(), assetId, requirePublishedCourse ? 1 : 0, exec.chapterId(), exec.chapterId());
        if (rows.isEmpty()) throw RagError.notFound();
        if (!rows.get(0).externalImageAllowed()) {
            throw new RagError(HttpStatus.FORBIDDEN, "EXTERNAL_IMAGE_NOT_ALLOWED", "该图示未开启第三方图片处理授权。");
        }
        String key = rows.get(0).fileKey();
        if (key == null || !key.matches("parsed/assets/[a-f0-9-]{36}\\.(png|jpg|webp)")) {
            throw RagError.notFound();
        }
        Path file = storageRoot.resolve(key);
        if (!Files.isRegularFile(file)) throw RagError.notFound();
        MediaType type = key.endsWith(".jpg") ? MediaType.IMAGE_JPEG
                : key.endsWith(".webp") ? MediaType.parseMediaType("image/webp") : MediaType.IMAGE_PNG;
        return new ImageFile(new FileSystemResource(file), type);
    }

    /** 承载经授权核验的本地图片文件及媒体类型。 */
    public record ImageFile(FileSystemResource resource, MediaType mediaType) {}

    /** 封装图示文件键与第三方图片外发授权标志。 */
    private record DbImageRow(String fileKey, boolean externalImageAllowed) {}

    /** 封装数据库回查到的单条切片及其版本发布和授权状态。 */
    private record DbChunkState(
            String chunkId, String documentId, String documentVersionId, String docTitle,
            String chapterId, String knowledgePointId, String title, String kind, String content,
            int pdfPageFrom, int pdfPageTo, String printedPageLabel, String assetId,
            boolean enabled, String chunkReview, String verReview, String indexStatus,
            String availabilityStatus, String currentVersionId,
            boolean externalTextAllowed, boolean externalImageAllowed, boolean studentPreviewAllowed,
            String sourceFormat
    ) {}

    /** 依据有效版本、启用切片修订与授权状态生成稳定指纹，任意停用或换版都会触发刷新。 */
    private String computeScopeRevision(
            long courseId,
            Long chapterId,
            Long knowledgePointId,
            List<RagData.PublishedVersion> versions
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append(courseId).append('|').append(chapterId).append('|').append(knowledgePointId).append('|');
        for (var v : versions) {
            sb.append(v.documentId()).append(':').append(v.versionId()).append(':').append(v.indexBuildId())
                    .append(':').append(v.externalTextProcessingAllowed()).append(':')
                    .append(v.externalImageProcessingAllowed()).append(';');
        }
        if (!versions.isEmpty()) {
            List<String> chunkFingerprints = db.query("""
                    SELECT CONCAT(k.id, ':', k.revision) AS fp
                    FROM knowledge_chunk k
                    JOIN document_version v ON v.id = k.document_version_id AND v.course_id = k.course_id
                    JOIN course_document d ON d.id = v.document_id AND d.course_id = v.course_id AND d.current_version_id = v.id
                    WHERE k.course_id = ? AND d.availability_status = 'ACTIVE'
                      AND v.review_status = 'APPROVED' AND v.index_status = 'READY'
                      AND k.is_enabled = 1 AND k.review_status = 'APPROVED'
                      AND (? IS NULL OR k.chapter_id = ?)
                      AND (? IS NULL OR k.knowledge_point_id = ?)
                    ORDER BY k.id
                    """, (rs, n) -> rs.getString("fp"), courseId, chapterId, chapterId, knowledgePointId, knowledgePointId);
            for (String fp : chunkFingerprints) {
                sb.append(fp).append(',');
            }
        }
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(sb.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("无法计算检索范围指纹", ex);
        }
    }
}

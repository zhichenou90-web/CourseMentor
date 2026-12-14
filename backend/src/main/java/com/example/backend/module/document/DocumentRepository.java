package com.example.backend.module.document;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 统一资料版本、解析任务、幂等回执和审计的数据访问。 */
@Component
class DocumentRepository {
    // 结构提示与已补齐的归属不再要求逐条复核，保留原始告警供追溯。
    static final String REVIEW_CONDITION = """
            (k.quality_status='WARNING' AND (
                k.knowledge_point_id IS NULL OR k.chapter_id IS NULL OR
                COALESCE(JSON_LENGTH(k.quality_flags_json), 0)=0 OR
                NOT JSON_CONTAINS(JSON_ARRAY('CODE_BLOCK_DETECTED','AUTO_FIGURE_CAPTION','UNMATCHED_KP'),
                                  k.quality_flags_json)
            ))
            """;
    static final String FIGURE_CONDITION = "(k.kind='FIGURE' OR k.asset_id IS NOT NULL)";

    private static final String JOB_SELECT = """
            SELECT j.*, v.document_id, v.revision, v.original_file_key, v.source_format, v.preview_file_key,
              v.markdown_file_key, v.ingest_page_from, v.ingest_page_to,
              v.external_text_processing_allowed, v.external_image_processing_allowed,
              v.auto_publish_on_index_ready,
              (d.availability_status = 'ACTIVE' AND NOT (d.current_version_id <=> v.id)
                AND NOT EXISTS (SELECT 1 FROM document_version newer
                   WHERE newer.course_id = v.course_id AND newer.document_id = v.document_id
                     AND newer.version_no > v.version_no)) AS candidate
            FROM document_job j
            JOIN document_version v ON v.id = j.document_version_id AND v.course_id = j.course_id
            JOIN course_document d ON d.id = v.document_id AND d.course_id = v.course_id
            """;
    private static final String VERSION_SELECT = """
            SELECT v.*, d.chapter_id, ch.title AS chapter_title, d.current_version_id, d.availability_status
            FROM document_version v
            JOIN course_document d ON d.id = v.document_id AND d.course_id = v.course_id
            LEFT JOIN chapter ch ON ch.id = d.chapter_id AND ch.course_id = d.course_id
            """;
    final JdbcTemplate db;

    /** 使用业务后端的数据源执行带参数的 SQL。 */
    DocumentRepository(JdbcTemplate db) {
        this.db = db;
    }

    /** 保存资料的持久化任务及校验归属所需字段。 */
    record Job(long id, long courseId, long versionId, long documentId, String type, int attempt,
               String status, int expectedRevision, int revision, Instant lease, Instant claimedAt,
               Instant finishedAt, String errorCode, String errorSummary, String resultDigest, String inputDigest,
               String originalKey, String sourceFormat, String previewKey, String markdownKey, boolean candidate,
               Integer pageFrom, Integer pageTo, boolean skipBlankPages, Integer ingestPageFrom, Integer ingestPageTo,
               boolean externalTextProcessingAllowed, boolean externalImageProcessingAllowed,
               boolean autoPublishOnIndexReady) {}

    /** 保存指定课程中某一资料版本的原件、格式、预览文件、标准 Markdown、解析结果、入库页范围和授权信息。 */
    record Version(long id, long courseId, long documentId, int versionNo, int revision, String title,
                   Long chapterId, String chapterTitle, Long currentVersionId, String availability,
                   String sourceNote, String licenseNote, DocumentData.Scope scope, String reviewStatus,
                   String indexStatus, String originalKey, String sourceFormat, String parsedKey, String previewKey,
                   String markdownKey, Integer ingestPageFrom, Integer ingestPageTo,
                   boolean autoPublishOnIndexReady, Instant updatedAt) {}

    /** 保存关键写入的请求摘要及首次响应。 */
    record Receipt(String digest, String response) {}

    /** 使用数据库自增主键创建资料、版本或任务。 */
    long insert(String sql, Object... args) {
        var keys = new GeneratedKeyHolder();
        db.update(connection -> {
            var statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            for (int i = 0; i < args.length; i++) statement.setObject(i + 1, args[i]);
            return statement;
        }, keys);
        return Objects.requireNonNull(keys.getKey()).longValue();
    }

    /** 检查课程存在，写操作可锁定该课程以串行处理同课上传和重试。 */
    void requireCourse(long courseId, boolean lock) {
        var ids = db.queryForList("SELECT id FROM course WHERE id = ?" + (lock ? " FOR UPDATE" : ""),
                Long.class, courseId);
        if (ids.isEmpty()) throw DocumentError.missing();
    }

    /** 查询某课程内资料的全部版本，最新的候选排在最前。 */
    List<Version> versions(long courseId, long documentId) {
        return db.query(VERSION_SELECT + " WHERE v.course_id = ? AND v.document_id = ? ORDER BY v.version_no DESC",
                DocumentRepository::versionRow, courseId, documentId);
    }

    /** 按完整的课程、资料和版本归属读取记录。 */
    Version version(long courseId, long documentId, long versionId) {
        Version version = optional(VERSION_SELECT + " WHERE v.course_id = ? AND v.document_id = ? AND v.id = ?",
                DocumentRepository::versionRow, courseId, documentId, versionId);
        if (version == null) throw DocumentError.missing();
        return version;
    }

    /** 按课程范围、章节和资料状态读取分页候选及总数。 */
    DocumentData.Page<Version> list(long courseId, Long chapterId, String keyword, String availability, int page, int size) {
        String filter = """
                WHERE d.course_id = ?
                  AND v.version_no = (SELECT MAX(vv.version_no) FROM document_version vv
                    WHERE vv.course_id = d.course_id AND vv.document_id = d.id)
                  AND (? IS NULL OR d.chapter_id = ?)
                  AND (? IS NULL OR LOCATE(?, v.title) > 0)
                  AND (? IS NULL OR ? = CASE WHEN d.availability_status <> 'ACTIVE' THEN 'DISABLED'
                    WHEN d.current_version_id IS NULL THEN 'UNPUBLISHED' ELSE 'PUBLISHED' END)
                """;
        Object[] params = {courseId, chapterId, chapterId, keyword, keyword, availability, availability};
        Long count = db.queryForObject("SELECT COUNT(*) FROM document_version v JOIN course_document d"
                + " ON d.id = v.document_id AND d.course_id = v.course_id " + filter, Long.class, params);
        List<Version> items = db.query(VERSION_SELECT + filter + " ORDER BY v.updated_at DESC, d.id DESC LIMIT ? OFFSET ?",
                DocumentRepository::versionRow, courseId, chapterId, chapterId, keyword, keyword,
                availability, availability, size, (page - 1L) * size);
        return new DocumentData.Page<>(items, page, size, count == null ? 0 : count);
    }

    /** 查询某版本的解析任务，未登记任务的旧版本可返回空。 */
    Job parseJob(long courseId, long versionId) {
        return optional(JOB_SELECT + " WHERE j.course_id = ? AND j.document_version_id = ? AND j.job_type = 'PARSE'",
                DocumentRepository::jobRow, courseId, versionId);
    }

    /** 读取指定版本的转标准 Markdown 任务。 */
    Job markdownJob(long courseId, long versionId) {
        return optional(JOB_SELECT + " WHERE j.course_id = ? AND j.document_version_id = ? AND j.job_type = 'CONVERT_MD'",
                DocumentRepository::jobRow, courseId, versionId);
    }

    /** 读取指定版本最新的候选生成任务。 */
    Job chunkJob(long courseId, long versionId) {
        return optional(JOB_SELECT + " WHERE j.course_id = ? AND j.document_version_id = ? AND j.job_type = 'RECHUNK'",
                DocumentRepository::jobRow, courseId, versionId);
    }

    /** 读取指定资料版本的索引构建任务。 */
    Job indexJob(long courseId, long versionId) {
        return optional(JOB_SELECT + " WHERE j.course_id=? AND j.document_version_id=? AND j.job_type='INDEX'",
                DocumentRepository::jobRow, courseId, versionId);
    }

    /** 读取任务的归属和最新执行状态，写入前只锁任务行。 */
    Job job(long id, boolean lock) {
        Job job = optional(JOB_SELECT + " WHERE j.id = ?" + (lock ? " FOR UPDATE OF j" : ""),
                DocumentRepository::jobRow, id);
        if (job == null) throw DocumentError.missing();
        return job;
    }

    /** 读取关键写入的已完成幂等回执。 */
    Receipt receipt(long actor, String scope, String operation, String key) {
        return optional("""
                SELECT request_digest, CAST(response_json AS CHAR) FROM operation_request
                WHERE actor_id = ? AND scope_key = ? AND operation_type = ? AND request_key = ?
                """, (rs, n) -> new Receipt(rs.getString(1), rs.getString(2)),
                actor, scope, operation, key);
    }

    /** 保存回执和业务结果标识，调用方在写事务内执行。 */
    void recordReceipt(long actor, String scope, String operation, String key, String digest, String id, String result) {
        db.update("""
                INSERT INTO operation_request(actor_id, scope_key, operation_type, request_key, request_digest,
                  status, result_resource_id, response_json) VALUES (?, ?, ?, ?, ?, 'SUCCEEDED', ?, ?)
                """, actor, scope, operation, key, digest, id, result);
    }

    /** 保存资料上传和人工重试的操作审计。 */
    void audit(long actor, long course, String action, String type, long target, String trace) {
        db.update("""
                INSERT INTO audit_event(actor_id, course_id, action, target_type, target_id, result_status, trace_id)
                VALUES (?, ?, ?, ?, ?, 'SUCCEEDED', ?)
                """, actor, course, action, type, Long.toString(target), trace);
    }

    /** 将持久化任务状态映射为公开状态与安全的失败提示。 */
    static DocumentData.JobView view(Job job) {
        if (job == null) return null;
        String status = "PENDING".equals(job.status()) ? "QUEUED" : job.status();
        return new DocumentData.JobView(Long.toString(job.id()), Long.toString(job.versionId()), job.type(),
                job.attempt(), status, job.claimedAt(), job.finishedAt(), job.errorCode(), job.errorSummary(),
                "FAILED".equals(status) && retryable(job.errorCode()) && job.candidate());
    }

    /** 判断任务失败是否属于允许重试的服务或传输故障。 */
    static boolean retryable(String code) {
        return "AI_UNAVAILABLE".equals(code) || "LEASE_EXPIRED".equals(code) || "PARSER_UNAVAILABLE".equals(code)
                || "OFFICE_CONVERTER_UNAVAILABLE".equals(code) || "OFFICE_CONVERT_FAILED".equals(code)
                || "DOCMIND_CONFIGURATION".equals(code) || "DOCMIND_UNAVAILABLE".equals(code)
                || "DOCMIND_FAILED".equals(code)
                || "INDEX_UNAVAILABLE".equals(code) || "INDEX_CONFIGURATION".equals(code);
    }

    /** 返回查询得到的第一条记录，供唯一键查询使用。 */
    private <T> T optional(String sql, RowMapper<T> row, Object... args) {
        List<T> result = db.query(sql, row, args);
        return result.isEmpty() ? null : result.get(0);
    }

    /** 汇总指定版本启用切片的质检分级数量和图示切片数量。 */
    DocumentData.QualitySummary qualitySummary(long courseId, long versionId) {
        return qualitySummaries(courseId, List.of(versionId))
                .getOrDefault(versionId, new DocumentData.QualitySummary(0, 0, 0, 0, 0));
    }

    /** 批量汇总一组资料版本启用切片的质检分级数量和图示切片数量，消除列表与详情页 N+1 查询。 */
    Map<Long, DocumentData.QualitySummary> qualitySummaries(long courseId, List<Long> versionIds) {
        if (versionIds == null || versionIds.isEmpty()) return Map.of();
        String placeholders = String.join(",", Collections.nCopies(versionIds.size(), "?"));
        Object[] params = new Object[versionIds.size() + 1];
        params[0] = courseId;
        for (int i = 0; i < versionIds.size(); i++) params[i + 1] = versionIds.get(i);
        Map<Long, DocumentData.QualitySummary> out = new LinkedHashMap<>();
        db.query("""
                SELECT document_version_id,
                  COALESCE(SUM(CASE WHEN quality_status = 'PASS' THEN 1 ELSE 0 END), 0) AS pass_cnt,
                  COALESCE(SUM(CASE WHEN quality_status = 'WARNING' THEN 1 ELSE 0 END), 0) AS warn_cnt,
                  COALESCE(SUM(CASE WHEN quality_status = 'ERROR' THEN 1 ELSE 0 END), 0) AS err_cnt,
                  SUM(%s) AS fig_cnt, SUM(%s) AS review_cnt
                FROM knowledge_chunk k
                WHERE course_id = ? AND is_enabled = 1 AND document_version_id IN (""".formatted(FIGURE_CONDITION, REVIEW_CONDITION) + placeholders + """
                )
                GROUP BY document_version_id
                """, rs -> {
            out.put(rs.getLong("document_version_id"), new DocumentData.QualitySummary(
                    rs.getInt("pass_cnt"), rs.getInt("warn_cnt"), rs.getInt("err_cnt"), rs.getInt("fig_cnt"), rs.getInt("review_cnt")));
        }, params);
        return out;
    }

    /** 按版本批量读取解析、切片与索引任务（外层键为 versionId，内层键为 jobType），消除 N+1 查询。 */
    Map<Long, Map<String, Job>> jobsByVersions(long courseId, List<Long> versionIds) {
        if (versionIds == null || versionIds.isEmpty()) return Map.of();
        String placeholders = String.join(",", Collections.nCopies(versionIds.size(), "?"));
        Object[] params = new Object[versionIds.size() + 1];
        params[0] = courseId;
        for (int i = 0; i < versionIds.size(); i++) params[i + 1] = versionIds.get(i);
        Map<Long, Map<String, Job>> out = new LinkedHashMap<>();
        List<Job> rows = db.query(JOB_SELECT + " WHERE j.course_id = ? AND j.document_version_id IN ("
                + placeholders + ")", DocumentRepository::jobRow, params);
        for (Job job : rows) {
            out.computeIfAbsent(job.versionId(), k -> new LinkedHashMap<>()).put(job.type(), job);
        }
        return out;
    }

    /** 查询指定课程所有启用的章节和知识点目录，供 AI 服务自动推荐归属。 */
    List<DocumentData.OutlineChapter> courseOutline(long courseId) {
        var chapters = db.query("""
                SELECT id, title FROM chapter
                WHERE course_id = ? AND status = 'ACTIVE'
                ORDER BY sort_order, id
                """, (rs, n) -> new Object[]{rs.getLong("id"), rs.getString("title")}, courseId);
        if (chapters.isEmpty()) return List.of();
        var pointsByChapter = new java.util.LinkedHashMap<Long, List<DocumentData.OutlinePoint>>();
        for (var ch : chapters) pointsByChapter.put((Long) ch[0], new java.util.ArrayList<>());
        db.query("""
                SELECT chapter_id, id, title FROM knowledge_point
                WHERE course_id = ? AND status = 'ACTIVE'
                ORDER BY sort_order, id
                """, rs -> {
            var bucket = pointsByChapter.get(rs.getLong("chapter_id"));
            if (bucket != null) {
                bucket.add(new DocumentData.OutlinePoint(rs.getString("id"), rs.getString("title")));
            }
        }, courseId);
        return chapters.stream()
                .map(ch -> new DocumentData.OutlineChapter(
                        Long.toString((Long) ch[0]), (String) ch[1], List.copyOf(pointsByChapter.get((Long) ch[0]))))
                .toList();
    }

    /** 按完整课程、资料和版本归属查询管理端资料图片资产的存储键。 */
    String adminAssetFileKey(long courseId, long documentId, long versionId, long assetId) {
        var rows = db.queryForList("""
                SELECT a.file_key FROM document_asset a
                JOIN document_version v ON v.id = a.document_version_id AND v.course_id = a.course_id
                WHERE a.course_id = ? AND v.document_id = ? AND a.document_version_id = ? AND a.id = ?
                """, String.class, courseId, documentId, versionId, assetId);
        if (rows.isEmpty()) throw DocumentError.missing();
        return rows.get(0);
    }

    /** 严格核对课程发布、当前正式版本及学生预览许可后返回图片资产存储键。 */
    String studentAssetFileKey(long courseId, long assetId) {
        var rows = db.queryForList("""
                SELECT a.file_key FROM document_asset a
                JOIN document_version v ON v.id = a.document_version_id AND v.course_id = a.course_id
                JOIN course_document d ON d.id = v.document_id AND d.course_id = v.course_id AND d.current_version_id = v.id
                JOIN course c ON c.id = d.course_id
                WHERE a.course_id = ? AND a.id = ?
                  AND c.status = 'PUBLISHED' AND d.availability_status = 'ACTIVE'
                  AND v.student_preview_allowed = 1 AND v.review_status = 'APPROVED' AND v.index_status = 'READY'
                """, String.class, courseId, assetId);
        if (rows.isEmpty()) throw DocumentError.missing();
        return rows.get(0);
    }

    /** 查询指定版本已落盘的图片资产摘要列表，按物理页序与入库顺序排列。 */
    List<DocumentData.AssetSummary> versionAssets(long courseId, long versionId) {
        return db.query("""
                SELECT id, asset_key, asset_type, pdf_page, caption_text, extract_source
                FROM document_asset
                WHERE course_id = ? AND document_version_id = ?
                ORDER BY pdf_page, id
                """, (rs, n) -> new DocumentData.AssetSummary(
                Long.toString(rs.getLong("id")),
                rs.getString("asset_key"),
                rs.getString("asset_type"),
                rs.getInt("pdf_page"),
                rs.getString("caption_text"),
                rs.getString("extract_source")), courseId, versionId);
    }

    /** 映射资料版本及四项独立授权。 */
    private static Version versionRow(ResultSet rs, int index) throws SQLException {
        String fmt = rs.getString("source_format");
        return new Version(rs.getLong("id"), rs.getLong("course_id"), rs.getLong("document_id"), rs.getInt("version_no"),
                rs.getInt("revision"), rs.getString("title"), rs.getObject("chapter_id", Long.class),
                rs.getString("chapter_title"), rs.getObject("current_version_id", Long.class),
                rs.getString("availability_status"), rs.getString("source_note"), rs.getString("license_note"),
                new DocumentData.Scope(rs.getBoolean("local_demo_use"), rs.getBoolean("student_preview_allowed"),
                        rs.getBoolean("external_text_processing_allowed"), rs.getBoolean("external_image_processing_allowed")),
                rs.getString("review_status"), rs.getString("index_status"), rs.getString("original_file_key"),
                fmt == null || fmt.isBlank() ? "PDF" : fmt,
                rs.getString("parsed_file_key"), rs.getString("preview_file_key"), rs.getString("markdown_file_key"),
                rs.getObject("ingest_page_from", Integer.class),
                rs.getObject("ingest_page_to", Integer.class), rs.getBoolean("auto_publish_on_index_ready"),
                instant(rs, "updated_at"));
    }

    /** 映射当前任务与关联版本的租约校验字段。 */
    private static Job jobRow(ResultSet rs, int index) throws SQLException {
        String fmt = rs.getString("source_format");
        return new Job(rs.getLong("id"), rs.getLong("course_id"), rs.getLong("document_version_id"),
                rs.getLong("document_id"), rs.getString("job_type"), rs.getInt("attempt_no"), rs.getString("status"),
                rs.getInt("expected_revision"), rs.getInt("revision"), instant(rs, "lease_expires_at"),
                instant(rs, "claimed_at"), instant(rs, "finished_at"), rs.getString("error_code"),
                rs.getString("error_summary"), rs.getString("result_digest"), rs.getString("input_digest"),
                rs.getString("original_file_key"), fmt == null || fmt.isBlank() ? "PDF" : fmt,
                rs.getString("preview_file_key"), rs.getString("markdown_file_key"), rs.getBoolean("candidate"),
                rs.getObject("pdf_page_from", Integer.class), rs.getObject("pdf_page_to", Integer.class),
                rs.getBoolean("skip_blank_pages"),
                rs.getObject("ingest_page_from", Integer.class), rs.getObject("ingest_page_to", Integer.class),
                rs.getBoolean("external_text_processing_allowed"), rs.getBoolean("external_image_processing_allowed"),
                rs.getBoolean("auto_publish_on_index_ready"));
    }

    /** 将以 UTC 写入的可空数据库时间转换为带时区时间点。 */
    private static Instant instant(ResultSet rs, String column) throws SQLException {
        var time = rs.getObject(column, LocalDateTime.class);
        return time == null ? null : time.toInstant(ZoneOffset.UTC);
    }
}

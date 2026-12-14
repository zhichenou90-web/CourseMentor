package com.example.backend.module.question;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** 实现管理端正式题库（含配图）的录入、多版本修订、审核流、发布下架及 CSV 批量预检导入。 */
@Service
public class QuestionAdminService {
    private static final Logger log = LoggerFactory.getLogger(QuestionAdminService.class);
    private static final int MAX_PAGE_SIZE = 100;
    private static final int MAX_CSV_ROWS = 500;
    private static final long MAX_CSV_BYTES = 2L * 1024 * 1024;
    private static final long PREVIEW_TTL_SECONDS = 1800L;
    private static final Set<String> VALID_DIFFICULTIES = Set.of("EASY", "MEDIUM", "HARD");
    private static final List<String> CSV_HEADER = List.of(
            "chapterId", "knowledgePointId", "stem", "optionA", "optionB", "optionC", "optionD",
            "correctOptionKey", "explanation", "difficulty", "sourceNote", "licenseNote"
    );

    private final JdbcTemplate db;
    private final QuestionAssetService assets;
    private final ObjectMapper json;
    private final Map<String, CsvPreviewBatch> previewBatches = new ConcurrentHashMap<>();

    /** 注入数据库模板、题库图片资产服务与 JSON 序列化器。 */
    public QuestionAdminService(JdbcTemplate db, QuestionAssetService assets, ObjectMapper json) {
        this.db = db;
        this.assets = assets;
        this.json = json;
    }

    /** 按课程、章节、知识点、难度、审核状态、发布状态和关键词分页查询管理端正式题库。 */
    public QuestionData.Page<QuestionData.AdminQuestionView> list(
            long courseId, Long chapterId, Long knowledgePointId, String difficulty,
            String reviewStatus, String availabilityStatus, String keyword, int page, int pageSize
    ) {
        requireCourse(courseId, false);
        int safePage = Math.max(1, page);
        int safeSize = Math.max(1, Math.min(pageSize, MAX_PAGE_SIZE));
        String cleanKeyword = keyword == null || keyword.isBlank() ? null : keyword.strip();
        String cleanDiff = normalizeNullable(difficulty);
        String cleanReview = normalizeNullable(reviewStatus);
        String cleanAvail = normalizeNullable(availabilityStatus);

        String filter = """
                WHERE q.course_id = ?
                  AND v.version_no = (SELECT MAX(vv.version_no) FROM question_version vv
                    WHERE vv.course_id = q.course_id AND vv.question_id = q.id)
                  AND (? IS NULL OR v.chapter_id = ?)
                  AND (? IS NULL OR v.knowledge_point_id = ?)
                  AND (? IS NULL OR v.difficulty = ?)
                  AND (? IS NULL OR v.review_status = ?)
                  AND (? IS NULL OR ? = CASE WHEN q.availability_status <> 'ACTIVE' THEN 'DISABLED'
                    WHEN q.current_version_id IS NULL THEN 'UNPUBLISHED' ELSE 'PUBLISHED' END)
                  AND (? IS NULL OR LOCATE(?, v.stem) > 0)
                """;
        Long total = db.queryForObject("""
                SELECT COUNT(*)
                FROM question q
                JOIN question_version v ON v.course_id = q.course_id AND v.question_id = q.id
                """ + filter, Long.class,
                courseId, chapterId, chapterId, knowledgePointId, knowledgePointId,
                cleanDiff, cleanDiff, cleanReview, cleanReview, cleanAvail, cleanAvail, cleanKeyword, cleanKeyword);
        long totalCount = total == null ? 0L : total;
        if (totalCount == 0L) {
            return new QuestionData.Page<>(List.of(), safePage, safeSize, 0L);
        }

        List<DbQuestionRow> rows = db.query("""
                SELECT q.id AS qid, q.course_id, q.origin_type, q.availability_status, q.current_version_id,
                  v.id AS vid, v.version_no, v.revision, v.chapter_id, ch.title AS chapter_title,
                  v.knowledge_point_id, kp.title AS kp_title, v.question_type, v.stem,
                  CAST(v.stem_images_json AS CHAR) AS stem_images_json,
                  CAST(v.options_json AS CHAR) AS options_json,
                  v.correct_option_key, v.explanation,
                  CAST(v.explanation_images_json AS CHAR) AS explanation_images_json,
                  v.difficulty, v.source_note, v.license_note, v.review_status, v.updated_at
                FROM question q
                JOIN question_version v ON v.course_id = q.course_id AND v.question_id = q.id
                JOIN chapter ch ON ch.course_id = v.course_id AND ch.id = v.chapter_id
                JOIN knowledge_point kp ON kp.course_id = v.course_id AND kp.id = v.knowledge_point_id
                """ + filter + " ORDER BY v.updated_at DESC, q.id DESC LIMIT ? OFFSET ?",
                (rs, n) -> mapQuestionRow(rs),
                courseId, chapterId, chapterId, knowledgePointId, knowledgePointId,
                cleanDiff, cleanDiff, cleanReview, cleanReview, cleanAvail, cleanAvail, cleanKeyword, cleanKeyword,
                safeSize, (safePage - 1L) * safeSize);

        return new QuestionData.Page<>(toAdminViews(courseId, rows, false), safePage, safeSize, totalCount);
    }

    /** 读取单道题目的详情及全部版本摘要列表。 */
    public QuestionData.AdminQuestionView detail(long courseId, long questionId) {
        List<DbQuestionRow> rows = db.query("""
                SELECT q.id AS qid, q.course_id, q.origin_type, q.availability_status, q.current_version_id,
                  v.id AS vid, v.version_no, v.revision, v.chapter_id, ch.title AS chapter_title,
                  v.knowledge_point_id, kp.title AS kp_title, v.question_type, v.stem,
                  CAST(v.stem_images_json AS CHAR) AS stem_images_json,
                  CAST(v.options_json AS CHAR) AS options_json,
                  v.correct_option_key, v.explanation,
                  CAST(v.explanation_images_json AS CHAR) AS explanation_images_json,
                  v.difficulty, v.source_note, v.license_note, v.review_status, v.updated_at
                FROM question q
                JOIN question_version v ON v.course_id = q.course_id AND v.question_id = q.id
                JOIN chapter ch ON ch.course_id = v.course_id AND ch.id = v.chapter_id
                JOIN knowledge_point kp ON kp.course_id = v.course_id AND kp.id = v.knowledge_point_id
                WHERE q.course_id = ? AND q.id = ?
                ORDER BY v.version_no DESC
                """, (rs, n) -> mapQuestionRow(rs), courseId, questionId);
        if (rows.isEmpty()) throw QuestionError.notFound();

        DbQuestionRow latest = rows.get(0);
        List<QuestionData.VersionBrief> briefs = rows.stream()
                .map(r -> new QuestionData.VersionBrief(
                        Long.toString(r.versionId()), r.versionNo(), r.revision(), r.reviewStatus(),
                        Objects.equals(r.currentVersionId(), r.versionId()), r.updatedAt()))
                .toList();
        return toAdminView(courseId, latest, briefs);
    }

    /** 读取指定题目特定版本的完整字段与修订号。 */
    public QuestionData.VersionView versionDetail(long courseId, long questionId, long versionId) {
        List<DbQuestionRow> rows = db.query("""
                SELECT q.id AS qid, q.course_id, q.origin_type, q.availability_status, q.current_version_id,
                  v.id AS vid, v.version_no, v.revision, v.chapter_id, ch.title AS chapter_title,
                  v.knowledge_point_id, kp.title AS kp_title, v.question_type, v.stem,
                  CAST(v.stem_images_json AS CHAR) AS stem_images_json,
                  CAST(v.options_json AS CHAR) AS options_json,
                  v.correct_option_key, v.explanation,
                  CAST(v.explanation_images_json AS CHAR) AS explanation_images_json,
                  v.difficulty, v.source_note, v.license_note, v.review_status, v.updated_at
                FROM question q
                JOIN question_version v ON v.course_id = q.course_id AND v.question_id = q.id
                JOIN chapter ch ON ch.course_id = v.course_id AND ch.id = v.chapter_id
                JOIN knowledge_point kp ON kp.course_id = v.course_id AND kp.id = v.knowledge_point_id
                WHERE q.course_id = ? AND q.id = ? AND v.id = ?
                """, (rs, n) -> mapQuestionRow(rs), courseId, questionId, versionId);
        if (rows.isEmpty()) throw QuestionError.notFound();
        DbQuestionRow r = rows.get(0);
        Map<String, String> altMap = collectAltTexts(courseId, List.of(r));
        return toVersionView(r, altMap);
    }

    /** 人工录入一道新单选题并自动创建第 1 版草稿。 */
    @Transactional
    public QuestionData.AdminQuestionView create(long actorId, long courseId, QuestionData.QuestionDraft draft, String traceId) {
        requireCourse(courseId, true);
        ValidatedDraft clean = validateDraft(courseId, draft);
        long questionId = insertId(
                "INSERT INTO question(course_id, availability_status, origin_type) VALUES (?, 'ACTIVE', 'MANUAL')",
                courseId);
        long versionId = insertVersion(courseId, questionId, 1, clean);
        audit(actorId, courseId, "QUESTION_CREATE", "QUESTION", questionId, versionId, traceId);
        return detail(courseId, questionId);
    }

    /** 基于既有版本创建新草稿版本，保持当前已发布版本在审核发布前继续服务。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public QuestionData.VersionView createVersion(
            long actorId, long courseId, long questionId, QuestionData.CreateVersionRequest request,
            String idempotencyKey, String traceId
    ) {
        requireIdempotencyKey(idempotencyKey);
        lockQuestion(courseId, questionId);
        String scope = "course:" + courseId + ":question:" + questionId;
        String digest = digestJson(request);
        String cached = findReceipt(actorId, scope, "QUESTION_VERSION_CREATE", idempotencyKey, digest);
        if (cached != null) return readJson(cached, QuestionData.VersionView.class);
        long baseVersionId = QuestionAssetService.parsePositiveId(request.baseVersionId());
        List<DbQuestionRow> baseRows = db.query("""
                SELECT q.id AS qid, q.course_id, q.origin_type, q.availability_status, q.current_version_id,
                  v.id AS vid, v.version_no, v.revision, v.chapter_id, ch.title AS chapter_title,
                  v.knowledge_point_id, kp.title AS kp_title, v.question_type, v.stem,
                  CAST(v.stem_images_json AS CHAR) AS stem_images_json,
                  CAST(v.options_json AS CHAR) AS options_json,
                  v.correct_option_key, v.explanation,
                  CAST(v.explanation_images_json AS CHAR) AS explanation_images_json,
                  v.difficulty, v.source_note, v.license_note, v.review_status, v.updated_at
                FROM question q
                JOIN question_version v ON v.course_id = q.course_id AND v.question_id = q.id
                JOIN chapter ch ON ch.course_id = v.course_id AND ch.id = v.chapter_id
                JOIN knowledge_point kp ON kp.course_id = v.course_id AND kp.id = v.knowledge_point_id
                WHERE q.course_id = ? AND q.id = ? AND v.id = ?
                """, (rs, n) -> mapQuestionRow(rs), courseId, questionId, baseVersionId);
        if (baseRows.isEmpty()) throw QuestionError.notFound();

        DbQuestionRow base = baseRows.get(0);
        ValidatedDraft clean = request.draft() != null
                ? validateDraft(courseId, request.draft())
                : validateDraft(courseId, draftFromRow(base));
        Integer maxNo = db.queryForObject(
                "SELECT MAX(version_no) FROM question_version WHERE course_id = ? AND question_id = ?",
                Integer.class, courseId, questionId);
        int nextNo = (maxNo == null ? 0 : maxNo) + 1;
        long newVersionId = insertVersion(courseId, questionId, nextNo, clean);
        QuestionData.VersionView view = versionDetail(courseId, questionId, newVersionId);
        saveReceipt(actorId, scope, "QUESTION_VERSION_CREATE", idempotencyKey, digest, Long.toString(newVersionId), writeJson(view));
        audit(actorId, courseId, "QUESTION_VERSION_CREATE", "QUESTION_VERSION", questionId, newVersionId, traceId);
        return view;
    }

    /** 编辑未发布的草稿或已退回版本，保存后重置为 DRAFT 并递增修订号。 */
    @Transactional
    public QuestionData.VersionView updateVersion(
            long actorId, long courseId, long questionId, long versionId,
            QuestionData.UpdateVersionRequest req, String traceId
    ) {
        DbQuestionRow current = lockVersion(courseId, questionId, versionId);
        if (Objects.equals(current.currentVersionId(), versionId)) {
            throw new QuestionError(HttpStatus.CONFLICT, "PUBLISHED_VERSION_IMMUTABLE",
                    "当前已发布版本不可直接修改，请创建新草稿版本。");
        }
        if (current.revision() != req.expectedRevision()) {
            throw QuestionError.revisionConflict();
        }
        QuestionData.QuestionDraft merged = mergeDraft(current, req);
        ValidatedDraft clean = validateDraft(courseId, merged);

        db.update("""
                UPDATE question_version
                SET chapter_id = ?, knowledge_point_id = ?, stem = ?, stem_images_json = ?,
                  options_json = ?, correct_option_key = ?, explanation = ?, explanation_images_json = ?,
                  difficulty = ?, source_note = ?, license_note = ?, review_status = 'DRAFT',
                  revision = revision + 1, updated_at = UTC_TIMESTAMP(3)
                WHERE course_id = ? AND question_id = ? AND id = ?
                """,
                clean.chapterId(), clean.knowledgePointId(), clean.stem(),
                clean.stemImagesJson(), clean.optionsJson(), clean.correctOptionKey(),
                clean.explanation(), clean.explanationImagesJson(), clean.difficulty(),
                clean.sourceNote(), clean.licenseNote(), courseId, questionId, versionId);
        audit(actorId, courseId, "QUESTION_VERSION_UPDATE", "QUESTION_VERSION", questionId, versionId, traceId);
        return versionDetail(courseId, questionId, versionId);
    }

    /** 将草稿或已退回版本提交至待审核状态。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public QuestionData.VersionView submitReview(
            long actorId, long courseId, long questionId, long versionId,
            QuestionData.SubmitReviewRequest req, String idempotencyKey, String traceId
    ) {
        requireIdempotencyKey(idempotencyKey);
        DbQuestionRow current = lockVersion(courseId, questionId, versionId);
        String scope = "course:" + courseId + ":question:" + questionId + ":version:" + versionId;
        String digest = digestJson(req);
        String cached = findReceipt(actorId, scope, "QUESTION_SUBMIT_REVIEW", idempotencyKey, digest);
        if (cached != null) return readJson(cached, QuestionData.VersionView.class);

        if (current.revision() != req.expectedRevision()) throw QuestionError.revisionConflict();
        if (!"DRAFT".equals(current.reviewStatus()) && !"RETURNED".equals(current.reviewStatus())) {
            throw new QuestionError(HttpStatus.CONFLICT, "INVALID_STATUS_TRANSITION", "仅草稿或已退回的题目版本可提交审核。");
        }
        db.update("""
                UPDATE question_version
                SET review_status = 'PENDING_REVIEW', revision = revision + 1, updated_at = UTC_TIMESTAMP(3)
                WHERE course_id = ? AND question_id = ? AND id = ?
                """, courseId, questionId, versionId);
        QuestionData.VersionView view = versionDetail(courseId, questionId, versionId);
        saveReceipt(actorId, scope, "QUESTION_SUBMIT_REVIEW", idempotencyKey, digest, Long.toString(versionId), writeJson(view));
        audit(actorId, courseId, "QUESTION_SUBMIT_REVIEW", "QUESTION_VERSION", questionId, versionId, traceId);
        return view;
    }

    /** 审核题目候选版本（允许对草稿或待审核版本直接批准通过或退回修正）。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public QuestionData.VersionView review(
            long actorId, long courseId, long questionId, long versionId,
            QuestionData.ReviewRequest req, String idempotencyKey, String traceId
    ) {
        requireIdempotencyKey(idempotencyKey);
        String decision = req.decision().strip().toUpperCase(Locale.ROOT);
        if (!"APPROVE".equals(decision) && !"RETURN".equals(decision)) {
            throw new QuestionError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "审核决定仅支持 APPROVE 或 RETURN。");
        }
        String cleanReason = req.reason() == null ? null : req.reason().strip();
        if ("RETURN".equals(decision) && (cleanReason == null || cleanReason.isEmpty())) {
            throw new QuestionError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "退回题目审核时请填写修正原因。");
        }
        DbQuestionRow current = lockVersion(courseId, questionId, versionId);
        String scope = "course:" + courseId + ":question:" + questionId + ":version:" + versionId;
        String digest = digestJson(req);
        String cached = findReceipt(actorId, scope, "QUESTION_REVIEW", idempotencyKey, digest);
        if (cached != null) return readJson(cached, QuestionData.VersionView.class);

        if (current.revision() != req.expectedRevision()) throw QuestionError.revisionConflict();
        if (Objects.equals(current.currentVersionId(), versionId)) {
            throw new QuestionError(HttpStatus.CONFLICT, "PUBLISHED_VERSION_IMMUTABLE", "已发布的当前版本不可重新审核。");
        }
        String nextStatus = "APPROVE".equals(decision) ? "APPROVED" : "RETURNED";
        if ("APPROVED".equals(nextStatus)) {
            requireActiveOutlineNode(courseId, current.chapterId(), current.knowledgePointId());
        } else {
            log.info("Question version returned traceId={} courseId={} questionId={} versionId={} reason={}",
                    traceId, courseId, questionId, versionId, cleanReason);
        }
        db.update("""
                UPDATE question_version
                SET review_status = ?, revision = revision + 1, updated_at = UTC_TIMESTAMP(3)
                WHERE course_id = ? AND question_id = ? AND id = ?
                """, nextStatus, courseId, questionId, versionId);
        QuestionData.VersionView view = versionDetail(courseId, questionId, versionId);
        saveReceipt(actorId, scope, "QUESTION_REVIEW", idempotencyKey, digest, Long.toString(versionId), writeJson(view));
        audit(actorId, courseId, "QUESTION_REVIEW_" + decision, "QUESTION_VERSION", questionId, versionId, traceId);
        return view;
    }

    /** 将审核通过的候选版本发布为当前正式练习版本。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public QuestionData.AdminQuestionView publish(
            long actorId, long courseId, long questionId,
            QuestionData.PublishRequest req, String idempotencyKey, String traceId
    ) {
        requireIdempotencyKey(idempotencyKey);
        long versionId = QuestionAssetService.parsePositiveId(req.versionId());
        DbQuestionRow target = lockVersion(courseId, questionId, versionId);
        String scope = "course:" + courseId + ":question:" + questionId;
        String digest = digestJson(req);
        String cached = findReceipt(actorId, scope, "QUESTION_PUBLISH", idempotencyKey, digest);
        if (cached != null) return readJson(cached, QuestionData.AdminQuestionView.class);

        if (target.revision() != req.expectedRevision()) throw QuestionError.revisionConflict();
        if (!"APPROVED".equals(target.reviewStatus())) {
            throw new QuestionError(HttpStatus.CONFLICT, "QUESTION_NOT_APPROVED", "题目版本须先审核通过才能发布。");
        }
        requireActiveOutlineNode(courseId, target.chapterId(), target.knowledgePointId());

        db.update("""
                UPDATE question
                SET current_version_id = ?, availability_status = 'ACTIVE', updated_at = UTC_TIMESTAMP(3)
                WHERE course_id = ? AND id = ?
                """, versionId, courseId, questionId);
        db.update("UPDATE question_version SET revision = revision + 1, updated_at = UTC_TIMESTAMP(3) WHERE id = ?", versionId);

        QuestionData.AdminQuestionView view = detail(courseId, questionId);
        saveReceipt(actorId, scope, "QUESTION_PUBLISH", idempotencyKey, digest, Long.toString(questionId), writeJson(view));
        audit(actorId, courseId, "QUESTION_PUBLISH", "QUESTION", questionId, versionId, traceId);
        return view;
    }

    /** 下架正式题目，立即退出学生新练习范围但保留历史版本与答题记录。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public QuestionData.AdminQuestionView unpublish(
            long actorId, long courseId, long questionId,
            QuestionData.UnpublishRequest req, String idempotencyKey, String traceId
    ) {
        requireIdempotencyKey(idempotencyKey);
        lockQuestion(courseId, questionId);
        String scope = "course:" + courseId + ":question:" + questionId;
        String digest = digestJson(req);
        String cached = findReceipt(actorId, scope, "QUESTION_UNPUBLISH", idempotencyKey, digest);
        if (cached != null) return readJson(cached, QuestionData.AdminQuestionView.class);

        List<DbQuestionRow> rows = db.query("""
                SELECT q.id AS qid, q.course_id, q.origin_type, q.availability_status, q.current_version_id,
                  v.id AS vid, v.version_no, v.revision, v.chapter_id, ch.title AS chapter_title,
                  v.knowledge_point_id, kp.title AS kp_title, v.question_type, v.stem,
                  CAST(v.stem_images_json AS CHAR) AS stem_images_json,
                  CAST(v.options_json AS CHAR) AS options_json,
                  v.correct_option_key, v.explanation,
                  CAST(v.explanation_images_json AS CHAR) AS explanation_images_json,
                  v.difficulty, v.source_note, v.license_note, v.review_status, v.updated_at
                FROM question q
                JOIN question_version v ON v.course_id = q.course_id AND v.question_id = q.id
                JOIN chapter ch ON ch.course_id = v.course_id AND ch.id = v.chapter_id
                JOIN knowledge_point kp ON kp.course_id = v.course_id AND kp.id = v.knowledge_point_id
                WHERE q.course_id = ? AND q.id = ?
                ORDER BY v.version_no DESC
                """, (rs, n) -> mapQuestionRow(rs), courseId, questionId);
        if (rows.isEmpty()) throw QuestionError.notFound();
        DbQuestionRow latest = rows.get(0);
        if (latest.revision() != req.expectedRevision()) throw QuestionError.revisionConflict();

        db.update("""
                UPDATE question SET availability_status = 'OFFLINE', updated_at = UTC_TIMESTAMP(3)
                WHERE course_id = ? AND id = ?
                """, courseId, questionId);
        db.update("UPDATE question_version SET revision = revision + 1, updated_at = UTC_TIMESTAMP(3) WHERE id = ?", latest.versionId());

        QuestionData.AdminQuestionView view = detail(courseId, questionId);
        saveReceipt(actorId, scope, "QUESTION_UNPUBLISH", idempotencyKey, digest, Long.toString(questionId), writeJson(view));
        audit(actorId, courseId, "QUESTION_UNPUBLISH", "QUESTION", questionId, latest.currentVersionId(), traceId);
        return view;
    }

    /** 逐行预检纯文本 UTF-8 CSV 题库模板，输出行级错误与疑似重复警告，无硬错误时生成短期预检批次。 */
    public QuestionData.CsvPreviewView previewCsv(long actorId, long courseId, MultipartFile file) {
        requireCourse(courseId, false);
        evictExpiredPreviews();
        if (file == null || file.isEmpty()) {
            throw new QuestionError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "请上传 UTF-8 编码的 CSV 题目文件。");
        }
        if (file.getSize() > MAX_CSV_BYTES) {
            throw new QuestionError(HttpStatus.PAYLOAD_TOO_LARGE, "PAYLOAD_TOO_LARGE", "CSV 文件不能超过 2 MiB。");
        }
        List<List<String>> rows = parseCsv(file);
        if (rows.isEmpty()) {
            throw new QuestionError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "CSV 文件内容为空。");
        }
        List<String> header = new ArrayList<>(rows.get(0));
        if (!header.isEmpty() && header.get(0).startsWith("\uFEFF")) {
            header.set(0, header.get(0).substring(1));
        }
        if (!CSV_HEADER.equals(header)) {
            throw new QuestionError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_CSV_HEADER",
                    "CSV 表头必须严格为：" + String.join(",", CSV_HEADER));
        }
        if (rows.size() - 1 > MAX_CSV_ROWS) {
            throw new QuestionError(HttpStatus.PAYLOAD_TOO_LARGE, "PAYLOAD_TOO_LARGE",
                    "单批 CSV 导入最多支持 " + MAX_CSV_ROWS + " 道题目。");
        }

        // 预加载当前课程启用的章节与知识点映射，以及已有题干集合用于疑似重复检查
        Map<Long, Set<Long>> activeOutline = loadActiveOutline(courseId);
        Set<String> existingStems = new HashSet<>(db.queryForList("""
                SELECT DISTINCT v.stem FROM question_version v WHERE v.course_id = ?
                """, String.class, courseId).stream().map(QuestionAdminService::normalizeStem).toList());
        Map<String, Integer> batchStems = new HashMap<>();

        List<QuestionData.CsvRowError> errors = new ArrayList<>();
        List<QuestionData.CsvWarning> warnings = new ArrayList<>();
        List<ValidatedDraft> validDrafts = new ArrayList<>();
        int invalidRows = 0;

        for (int i = 1; i < rows.size(); i++) {
            int rowNo = i + 1;
            List<String> cols = rows.get(i);
            if (cols.stream().allMatch(String::isBlank)) continue;
            if (cols.size() != CSV_HEADER.size()) {
                errors.add(new QuestionData.CsvRowError(rowNo, "row", "INVALID_COLUMN_COUNT",
                        "列数不匹配，应为 " + CSV_HEADER.size() + " 列，实际为 " + cols.size() + " 列。"));
                invalidRows++;
                continue;
            }
            int errStart = errors.size();
            Long chapterId = parseCsvLong(cols.get(0), rowNo, "chapterId", errors);
            Long kpId = parseCsvLong(cols.get(1), rowNo, "knowledgePointId", errors);
            if (chapterId != null && kpId != null) {
                Set<Long> pts = activeOutline.get(chapterId);
                if (pts == null) {
                    errors.add(new QuestionData.CsvRowError(rowNo, "chapterId", "INVALID_CHAPTER", "章节不存在、已停用或不属于当前课程。"));
                } else if (!pts.contains(kpId)) {
                    errors.add(new QuestionData.CsvRowError(rowNo, "knowledgePointId", "INVALID_KP", "知识点不存在、已停用或不属于指定章节。"));
                }
            }
            String stem = cols.get(2).strip();
            if (stem.isEmpty()) errors.add(new QuestionData.CsvRowError(rowNo, "stem", "REQUIRED", "题干不能为空。"));
            else if (stem.length() > 8000) errors.add(new QuestionData.CsvRowError(rowNo, "stem", "MAX_LENGTH", "题干不能超过 8000 个字符。"));

            String optA = cols.get(3).strip();
            String optB = cols.get(4).strip();
            String optC = cols.get(5).strip();
            String optD = cols.get(6).strip();
            if (optA.isEmpty()) errors.add(new QuestionData.CsvRowError(rowNo, "optionA", "REQUIRED", "选项 A 不能为空。"));
            else if (optA.length() > 2000) errors.add(new QuestionData.CsvRowError(rowNo, "optionA", "MAX_LENGTH", "选项 A 不能超过 2000 个字符。"));
            if (optB.isEmpty()) errors.add(new QuestionData.CsvRowError(rowNo, "optionB", "REQUIRED", "选项 B 不能为空。"));
            else if (optB.length() > 2000) errors.add(new QuestionData.CsvRowError(rowNo, "optionB", "MAX_LENGTH", "选项 B 不能超过 2000 个字符。"));
            if (optC.length() > 2000) errors.add(new QuestionData.CsvRowError(rowNo, "optionC", "MAX_LENGTH", "选项 C 不能超过 2000 个字符。"));
            if (optD.length() > 2000) errors.add(new QuestionData.CsvRowError(rowNo, "optionD", "MAX_LENGTH", "选项 D 不能超过 2000 个字符。"));
            List<QuestionData.OptionInput> options = new ArrayList<>();
            if (!optA.isEmpty()) options.add(new QuestionData.OptionInput("A", optA, null));
            if (!optB.isEmpty()) options.add(new QuestionData.OptionInput("B", optB, null));
            if (!optC.isEmpty()) options.add(new QuestionData.OptionInput("C", optC, null));
            if (!optD.isEmpty()) options.add(new QuestionData.OptionInput("D", optD, null));

            String correct = cols.get(7).strip().toUpperCase(Locale.ROOT);
            boolean answerValid = options.stream().anyMatch(o -> o.key().equals(correct));
            if (!answerValid) {
                errors.add(new QuestionData.CsvRowError(rowNo, "correctOptionKey", "INVALID_ANSWER",
                        "正确选项必须指向当前行已填写文本的有效选项键。"));
            }
            String explanation = cols.get(8).strip();
            if (explanation.isEmpty()) errors.add(new QuestionData.CsvRowError(rowNo, "explanation", "REQUIRED", "答案解析不能为空。"));
            else if (explanation.length() > 8000) errors.add(new QuestionData.CsvRowError(rowNo, "explanation", "MAX_LENGTH", "答案解析不能超过 8000 个字符。"));
            String difficulty = cols.get(9).strip().toUpperCase(Locale.ROOT);
            if (!VALID_DIFFICULTIES.contains(difficulty)) {
                errors.add(new QuestionData.CsvRowError(rowNo, "difficulty", "INVALID_DIFFICULTY", "难度必须为 EASY、MEDIUM 或 HARD。"));
            }
            String sourceNote = cols.get(10).strip();
            if (sourceNote.isEmpty()) errors.add(new QuestionData.CsvRowError(rowNo, "sourceNote", "REQUIRED", "题目来源说明不能为空。"));
            else if (sourceNote.length() > 512) errors.add(new QuestionData.CsvRowError(rowNo, "sourceNote", "MAX_LENGTH", "题目来源说明不能超过 512 个字符。"));
            String licenseNote = cols.get(11).strip();
            if (licenseNote.isEmpty()) errors.add(new QuestionData.CsvRowError(rowNo, "licenseNote", "REQUIRED", "授权说明不能为空。"));
            else if (licenseNote.length() > 512) errors.add(new QuestionData.CsvRowError(rowNo, "licenseNote", "MAX_LENGTH", "授权说明不能超过 512 个字符。"));

            if (errors.size() > errStart) {
                invalidRows++;
                continue;
            }
            String normStem = normalizeStem(stem);
            if (existingStems.contains(normStem)) {
                warnings.add(new QuestionData.CsvWarning(rowNo, "DUPLICATE_IN_COURSE", "题干与本课程题库中已有题目高度重复。"));
            } else if (batchStems.containsKey(normStem)) {
                warnings.add(new QuestionData.CsvWarning(rowNo, "DUPLICATE_IN_BATCH",
                        "题干与本文件第 " + batchStems.get(normStem) + " 行重复。"));
            } else {
                batchStems.put(normStem, rowNo);
            }
            validDrafts.add(new ValidatedDraft(
                    chapterId, kpId, stem, null, writeJson(options), correct,
                    explanation, null, difficulty, sourceNote, licenseNote
            ));
        }

        if (!errors.isEmpty() || validDrafts.isEmpty()) {
            return new QuestionData.CsvPreviewView(null, null, validDrafts.size(), invalidRows, warnings, errors);
        }
        String previewId = "csv-" + UUID.randomUUID();
        Instant expiresAt = Instant.now().plusSeconds(PREVIEW_TTL_SECONDS);
        previewBatches.put(previewId, new CsvPreviewBatch(previewId, actorId, courseId, expiresAt, !warnings.isEmpty(), validDrafts));
        return new QuestionData.CsvPreviewView(previewId, expiresAt, validDrafts.size(), 0, warnings, List.of());
    }

    /** 确认将已通过预检的 CSV 批次整批写入课程草稿题库（事务性，支持幂等重试，提交后才清理暂存批次）。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public QuestionData.CsvConfirmView confirmCsv(
            long actorId, long courseId, QuestionData.CsvConfirmRequest req, String idempotencyKey, String traceId
    ) {
        requireIdempotencyKey(idempotencyKey);
        requireCourse(courseId, true);
        String scope = "course:" + courseId + ":csv-import";
        String digest = digestJson(req);
        String cached = findReceipt(actorId, scope, "QUESTION_CSV_IMPORT", idempotencyKey, digest);
        if (cached != null) return readJson(cached, QuestionData.CsvConfirmView.class);

        evictExpiredPreviews();
        CsvPreviewBatch batch = previewBatches.get(req.previewId());
        if (batch == null || batch.actorId() != actorId || batch.courseId() != courseId) {
            throw new QuestionError(HttpStatus.CONFLICT, "DRAFT_EXPIRED", "预检批次不存在或已过期，请重新上传 CSV 预检。");
        }
        if (batch.hasWarnings() && !Boolean.TRUE.equals(req.acceptDuplicateWarnings())) {
            throw new QuestionError(HttpStatus.UNPROCESSABLE_ENTITY, "DUPLICATE_WARNING_UNCONFIRMED",
                    "当前批次存在疑似重复题目警告，请确认并勾选忽略重复警告后再提交。");
        }

        Map<Long, Set<Long>> activeOutline = loadActiveOutline(courseId);
        for (ValidatedDraft draft : batch.drafts()) {
            Set<Long> pts = activeOutline.get(draft.chapterId());
            if (pts == null || !pts.contains(draft.knowledgePointId())) {
                throw new QuestionError(HttpStatus.CONFLICT, "OUTLINE_CHANGED",
                        "导入前目标章节或知识点状态已变化，请重新预检 CSV。");
            }
        }

        List<String> createdIds = new ArrayList<>();
        for (ValidatedDraft draft : batch.drafts()) {
            long qid = insertId(
                    "INSERT INTO question(course_id, availability_status, origin_type) VALUES (?, 'ACTIVE', 'CSV_IMPORT')",
                    courseId);
            insertVersion(courseId, qid, 1, draft);
            createdIds.add(Long.toString(qid));
        }

        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            String pid = req.previewId();
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    previewBatches.remove(pid);
                }
            });
        } else {
            previewBatches.remove(req.previewId());
        }

        QuestionData.CsvConfirmView view = new QuestionData.CsvConfirmView(createdIds.size(), createdIds);
        saveReceipt(actorId, scope, "QUESTION_CSV_IMPORT", idempotencyKey, digest, req.previewId(), writeJson(view));
        audit(actorId, courseId, "QUESTION_CSV_IMPORT", "COURSE", courseId, null, traceId);
        return view;
    }

    /** 校验草稿全部业务字段、课程目录一致性及图片资产归属。 */
    private ValidatedDraft validateDraft(long courseId, QuestionData.QuestionDraft draft) {
        String type = draft.questionType() == null || draft.questionType().isBlank()
                ? "SINGLE_CHOICE" : draft.questionType().strip().toUpperCase(Locale.ROOT);
        if (!"SINGLE_CHOICE".equals(type)) {
            throw new QuestionError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "首版正式题库仅支持 SINGLE_CHOICE 单选题。");
        }
        long chapterId = QuestionAssetService.parsePositiveId(draft.chapterId());
        long knowledgePointId = QuestionAssetService.parsePositiveId(draft.knowledgePointId());
        requireActiveOutlineNode(courseId, chapterId, knowledgePointId);

        String stem = draft.stem().strip();
        String explanation = draft.explanation().strip();
        String sourceNote = draft.sourceNote().strip();
        String licenseNote = draft.licenseNote().strip();
        if (stem.isEmpty() || explanation.isEmpty() || sourceNote.isEmpty() || licenseNote.isEmpty()) {
            throw new QuestionError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "题干、解析、来源与授权说明均不能为空。");
        }
        String difficulty = draft.difficulty().strip().toUpperCase(Locale.ROOT);
        if (!VALID_DIFFICULTIES.contains(difficulty)) {
            throw new QuestionError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "难度必须为 EASY、MEDIUM 或 HARD。");
        }
        if (draft.options() == null || draft.options().size() < 2 || draft.options().size() > 8) {
            throw new QuestionError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "单选题至少需要 2 个且不超过 8 个选项。");
        }

        List<String> allAssetIds = new ArrayList<>();
        List<String> stemImages = cleanAssetIds(draft.stemImageAssetIds(), 4, "题干配图");
        List<String> explanationImages = cleanAssetIds(draft.explanationImageAssetIds(), 4, "解析配图");
        allAssetIds.addAll(stemImages);
        allAssetIds.addAll(explanationImages);

        Set<String> seenKeys = new LinkedHashSet<>();
        List<QuestionData.OptionInput> cleanOptions = new ArrayList<>();
        for (QuestionData.OptionInput opt : draft.options()) {
            String key = opt.key().strip().toUpperCase(Locale.ROOT);
            String text = opt.text().strip();
            if (key.isEmpty() || text.isEmpty()) {
                throw new QuestionError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "每个选项都必须填写选项键和内容。");
            }
            if (!seenKeys.add(key)) {
                throw new QuestionError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "存在重复的选项键：" + key);
            }
            String imgId = opt.imageAssetId() == null || opt.imageAssetId().isBlank() ? null : opt.imageAssetId().strip();
            if (imgId != null) allAssetIds.add(imgId);
            cleanOptions.add(new QuestionData.OptionInput(key, text, imgId));
        }

        String correctKey = draft.correctOptionKey().strip().toUpperCase(Locale.ROOT);
        if (!seenKeys.contains(correctKey)) {
            throw new QuestionError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "标准答案必须指向已有选项键。");
        }
        assets.verifyAndLoadAltTexts(courseId, allAssetIds);

        return new ValidatedDraft(
                chapterId,
                knowledgePointId,
                stem,
                stemImages.isEmpty() ? null : writeJson(stemImages),
                writeJson(cleanOptions),
                correctKey,
                explanation,
                explanationImages.isEmpty() ? null : writeJson(explanationImages),
                difficulty,
                sourceNote,
                licenseNote
        );
    }

    /** 校验并去重单组图片资产标识列表，限制单区配图数量。 */
    private static List<String> cleanAssetIds(List<String> raw, int maxCount, String label) {
        if (raw == null || raw.isEmpty()) return List.of();
        List<String> cleaned = raw.stream().filter(s -> s != null && !s.isBlank()).map(String::strip).distinct().toList();
        if (cleaned.size() > maxCount) {
            throw new QuestionError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", label + "最多支持 " + maxCount + " 张图片。");
        }
        return cleaned;
    }

    /** 将更新请求与既有版本字段合并成完整草稿供统一校验。 */
    private QuestionData.QuestionDraft mergeDraft(DbQuestionRow cur, QuestionData.UpdateVersionRequest req) {
        List<QuestionData.OptionInput> existingOpts = parseOptions(cur.optionsJson());
        return new QuestionData.QuestionDraft(
                req.chapterId() != null ? req.chapterId() : Long.toString(cur.chapterId()),
                req.knowledgePointId() != null ? req.knowledgePointId() : Long.toString(cur.knowledgePointId()),
                "SINGLE_CHOICE",
                req.stem() != null ? req.stem() : cur.stem(),
                req.stemImageAssetIds() != null ? req.stemImageAssetIds() : parseIdList(cur.stemImagesJson()),
                req.options() != null ? req.options() : existingOpts,
                req.correctOptionKey() != null ? req.correctOptionKey() : cur.correctOptionKey(),
                req.explanation() != null ? req.explanation() : cur.explanation(),
                req.explanationImageAssetIds() != null ? req.explanationImageAssetIds() : parseIdList(cur.explanationImagesJson()),
                req.difficulty() != null ? req.difficulty() : cur.difficulty(),
                req.sourceNote() != null ? req.sourceNote() : cur.sourceNote(),
                req.licenseNote() != null ? req.licenseNote() : cur.licenseNote()
        );
    }

    /** 从已有版本记录构造等价草稿载荷。 */
    private QuestionData.QuestionDraft draftFromRow(DbQuestionRow cur) {
        return new QuestionData.QuestionDraft(
                Long.toString(cur.chapterId()),
                Long.toString(cur.knowledgePointId()),
                cur.questionType(),
                cur.stem(),
                parseIdList(cur.stemImagesJson()),
                parseOptions(cur.optionsJson()),
                cur.correctOptionKey(),
                cur.explanation(),
                parseIdList(cur.explanationImagesJson()),
                cur.difficulty(),
                cur.sourceNote(),
                cur.licenseNote()
        );
    }

    /** 插入题目草稿版本并返回新生成的主键。 */
    private long insertVersion(long courseId, long questionId, int versionNo, ValidatedDraft clean) {
        return insertId("""
                INSERT INTO question_version(course_id, question_id, version_no, revision, chapter_id, knowledge_point_id,
                  question_type, stem, stem_images_json, options_json, correct_option_key, explanation,
                  explanation_images_json, difficulty, source_note, license_note, review_status)
                VALUES (?, ?, ?, 1, ?, ?, 'SINGLE_CHOICE', ?, ?, ?, ?, ?, ?, ?, ?, ?, 'DRAFT')
                """,
                courseId, questionId, versionNo, clean.chapterId(), clean.knowledgePointId(),
                clean.stem(), clean.stemImagesJson(), clean.optionsJson(), clean.correctOptionKey(),
                clean.explanation(), clean.explanationImagesJson(), clean.difficulty(),
                clean.sourceNote(), clean.licenseNote());
    }

    /** 校验课程存在，写操作可选加行锁。 */
    private void requireCourse(long courseId, boolean lock) {
        var ids = db.queryForList("SELECT id FROM course WHERE id = ?" + (lock ? " FOR UPDATE" : ""), Long.class, courseId);
        if (ids.isEmpty()) throw QuestionError.notFound();
    }

    /** 锁定课程下的目标题目行。 */
    private void lockQuestion(long courseId, long questionId) {
        var ids = db.queryForList("SELECT id FROM question WHERE course_id = ? AND id = ? FOR UPDATE",
                Long.class, courseId, questionId);
        if (ids.isEmpty()) throw QuestionError.notFound();
    }

    /** 加锁读取指定题目与版本记录。 */
    private DbQuestionRow lockVersion(long courseId, long questionId, long versionId) {
        lockQuestion(courseId, questionId);
        List<DbQuestionRow> rows = db.query("""
                SELECT q.id AS qid, q.course_id, q.origin_type, q.availability_status, q.current_version_id,
                  v.id AS vid, v.version_no, v.revision, v.chapter_id, ch.title AS chapter_title,
                  v.knowledge_point_id, kp.title AS kp_title, v.question_type, v.stem,
                  CAST(v.stem_images_json AS CHAR) AS stem_images_json,
                  CAST(v.options_json AS CHAR) AS options_json,
                  v.correct_option_key, v.explanation,
                  CAST(v.explanation_images_json AS CHAR) AS explanation_images_json,
                  v.difficulty, v.source_note, v.license_note, v.review_status, v.updated_at
                FROM question q
                JOIN question_version v ON v.course_id = q.course_id AND v.question_id = q.id
                JOIN chapter ch ON ch.course_id = v.course_id AND ch.id = v.chapter_id
                JOIN knowledge_point kp ON kp.course_id = v.course_id AND kp.id = v.knowledge_point_id
                WHERE q.course_id = ? AND q.id = ? AND v.id = ?
                FOR UPDATE OF v
                """, (rs, n) -> mapQuestionRow(rs), courseId, questionId, versionId);
        if (rows.isEmpty()) throw QuestionError.notFound();
        return rows.get(0);
    }

    /** 校验章节与知识点均启用且严格归属同一课程。 */
    private void requireActiveOutlineNode(long courseId, long chapterId, long knowledgePointId) {
        List<Long> ok = db.queryForList("""
                SELECT kp.id
                FROM chapter ch
                JOIN knowledge_point kp ON kp.course_id = ch.course_id AND kp.chapter_id = ch.id
                WHERE ch.course_id = ? AND ch.id = ? AND kp.id = ?
                  AND ch.status = 'ACTIVE' AND kp.status = 'ACTIVE'
                """, Long.class, courseId, chapterId, knowledgePointId);
        if (ok.isEmpty()) {
            throw new QuestionError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED",
                    "所选章节或知识点不存在、已停用或不属于当前课程。");
        }
    }

    /** 加载指定课程所有启用章节到其启用知识点集合的映射。 */
    private Map<Long, Set<Long>> loadActiveOutline(long courseId) {
        Map<Long, Set<Long>> map = new HashMap<>();
        db.query("""
                SELECT ch.id AS chapter_id, kp.id AS kp_id
                FROM chapter ch
                LEFT JOIN knowledge_point kp
                  ON kp.course_id = ch.course_id AND kp.chapter_id = ch.id AND kp.status = 'ACTIVE'
                WHERE ch.course_id = ? AND ch.status = 'ACTIVE'
                """, rs -> {
            long chId = rs.getLong("chapter_id");
            Set<Long> pts = map.computeIfAbsent(chId, k -> new HashSet<>());
            Long kpId = rs.getObject("kp_id", Long.class);
            if (kpId != null) pts.add(kpId);
        }, courseId);
        return map;
    }

    /** 批量转换数据库行列表为管理端题目视图。 */
    private List<QuestionData.AdminQuestionView> toAdminViews(long courseId, List<DbQuestionRow> rows, boolean withVersions) {
        Map<String, String> altMap = collectAltTexts(courseId, rows);
        return rows.stream().map(r -> toAdminViewWithAlt(r, altMap, withVersions ? List.of() : null)).toList();
    }

    /** 将单条记录及版本摘要列表转换为管理端详情视图。 */
    private QuestionData.AdminQuestionView toAdminView(
            long courseId, DbQuestionRow r, List<QuestionData.VersionBrief> briefs
    ) {
        Map<String, String> altMap = collectAltTexts(courseId, List.of(r));
        return toAdminViewWithAlt(r, altMap, briefs);
    }

    /** 使用预加载的图片替代文本映射组装管理端题目视图。 */
    private QuestionData.AdminQuestionView toAdminViewWithAlt(
            DbQuestionRow r, Map<String, String> altMap, List<QuestionData.VersionBrief> briefs
    ) {
        return new QuestionData.AdminQuestionView(
                Long.toString(r.questionId()),
                Long.toString(r.courseId()),
                r.originType(),
                mapAvailability(r.availabilityStatus(), r.currentVersionId()),
                r.currentVersionId() == null ? null : Long.toString(r.currentVersionId()),
                Long.toString(r.versionId()),
                r.versionNo(),
                r.revision(),
                Long.toString(r.chapterId()),
                r.chapterTitle(),
                Long.toString(r.knowledgePointId()),
                r.knowledgePointTitle(),
                r.questionType(),
                r.stem(),
                toImageRefs(parseIdList(r.stemImagesJson()), altMap),
                toOptionViews(parseOptions(r.optionsJson()), altMap),
                r.correctOptionKey(),
                r.explanation(),
                toImageRefs(parseIdList(r.explanationImagesJson()), altMap),
                r.difficulty(),
                r.sourceNote(),
                r.licenseNote(),
                r.reviewStatus(),
                r.updatedAt(),
                briefs
        );
    }

    /** 将单条记录转换为版本详情视图。 */
    private QuestionData.VersionView toVersionView(DbQuestionRow r, Map<String, String> altMap) {
        return new QuestionData.VersionView(
                Long.toString(r.questionId()),
                Long.toString(r.versionId()),
                r.versionNo(),
                r.revision(),
                Long.toString(r.chapterId()),
                r.chapterTitle(),
                Long.toString(r.knowledgePointId()),
                r.knowledgePointTitle(),
                r.questionType(),
                r.stem(),
                toImageRefs(parseIdList(r.stemImagesJson()), altMap),
                toOptionViews(parseOptions(r.optionsJson()), altMap),
                r.correctOptionKey(),
                r.explanation(),
                toImageRefs(parseIdList(r.explanationImagesJson()), altMap),
                r.difficulty(),
                r.sourceNote(),
                r.licenseNote(),
                r.reviewStatus(),
                Objects.equals(r.currentVersionId(), r.versionId()),
                r.updatedAt()
        );
    }

    /** 汇总本批次题目引用的全部图片资产并一次性加载其替代文本。 */
    private Map<String, String> collectAltTexts(long courseId, List<DbQuestionRow> rows) {
        List<String> ids = new ArrayList<>();
        for (DbQuestionRow r : rows) {
            ids.addAll(parseIdList(r.stemImagesJson()));
            ids.addAll(parseIdList(r.explanationImagesJson()));
            for (QuestionData.OptionInput opt : parseOptions(r.optionsJson())) {
                if (opt.imageAssetId() != null && !opt.imageAssetId().isBlank()) ids.add(opt.imageAssetId());
            }
        }
        return assets.loadAltTextsLenient(courseId, ids);
    }

    /** 将图片资产标识列表转换为附带 altText 的图片引用列表。 */
    static List<QuestionData.ImageRef> toImageRefs(List<String> ids, Map<String, String> altMap) {
        return ids.stream().map(id -> new QuestionData.ImageRef(id, altMap.get(id))).toList();
    }

    /** 将持久化选项列表转换为带图片替代文本的展示视图列表。 */
    static List<QuestionData.OptionView> toOptionViews(List<QuestionData.OptionInput> options, Map<String, String> altMap) {
        return options.stream().map(o -> new QuestionData.OptionView(
                o.key(), o.text(), o.imageAssetId(),
                o.imageAssetId() == null ? null : altMap.get(o.imageAssetId()))).toList();
    }

    /** 将库内启用状态与当前发布指针映射为接口约定的发布状态枚举。 */
    static String mapAvailability(String dbAvailability, Long currentVersionId) {
        if (!"ACTIVE".equals(dbAvailability)) return "DISABLED";
        return currentVersionId == null ? "UNPUBLISHED" : "PUBLISHED";
    }

    /** 从 ResultSet 映射题目与版本联查行。 */
    private static DbQuestionRow mapQuestionRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        Timestamp ts = rs.getTimestamp("updated_at");
        return new DbQuestionRow(
                rs.getLong("qid"),
                rs.getLong("course_id"),
                rs.getString("origin_type"),
                rs.getString("availability_status"),
                rs.getObject("current_version_id", Long.class),
                rs.getLong("vid"),
                rs.getInt("version_no"),
                rs.getInt("revision"),
                rs.getLong("chapter_id"),
                rs.getString("chapter_title"),
                rs.getLong("knowledge_point_id"),
                rs.getString("kp_title"),
                rs.getString("question_type"),
                rs.getString("stem"),
                rs.getString("stem_images_json"),
                rs.getString("options_json"),
                rs.getString("correct_option_key"),
                rs.getString("explanation"),
                rs.getString("explanation_images_json"),
                rs.getString("difficulty"),
                rs.getString("source_note"),
                rs.getString("license_note"),
                rs.getString("review_status"),
                ts == null ? Instant.now() : ts.toInstant()
        );
    }

    /** 执行带自增主键返回的插入语句。 */
    private long insertId(String sql, Object... args) {
        var keys = new GeneratedKeyHolder();
        db.update(conn -> {
            var ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
            return ps;
        }, keys);
        return Objects.requireNonNull(keys.getKey()).longValue();
    }

    /** 校验必须提供非空的幂等请求头。 */
    private static void requireIdempotencyKey(String key) {
        if (key == null || key.isBlank() || key.length() > 128) {
            throw QuestionError.missingIdempotencyKey();
        }
    }

    /** 查询既有幂等回执；同键不同摘要时抛出 409 冲突。 */
    private String findReceipt(long actorId, String scope, String op, String key, String digest) {
        List<String[]> rows = db.query("""
                SELECT request_digest, CAST(response_json AS CHAR)
                FROM operation_request
                WHERE actor_id = ? AND scope_key = ? AND operation_type = ? AND request_key = ?
                """, (rs, n) -> new String[]{rs.getString(1), rs.getString(2)}, actorId, scope, op, key);
        if (rows.isEmpty()) return null;
        if (!Objects.equals(rows.get(0)[0], digest)) throw QuestionError.idempotencyConflict();
        return rows.get(0)[1];
    }

    /** 在写事务内持久化操作幂等回执。 */
    private void saveReceipt(long actorId, String scope, String op, String key, String digest, String resId, String responseJson) {
        db.update("""
                INSERT INTO operation_request(actor_id, scope_key, operation_type, request_key, request_digest,
                  status, result_resource_id, response_json)
                VALUES (?, ?, ?, ?, ?, 'SUCCEEDED', ?, ?)
                """, actorId, scope, op, key, digest, resId, responseJson);
    }

    /** 写入题库关键操作的审计事件。 */
    private void audit(long actorId, long courseId, String action, String targetType, long targetId, Long versionId, String traceId) {
        db.update("""
                INSERT INTO audit_event(actor_id, course_id, action, target_type, target_id, target_version_id, result_status, trace_id)
                VALUES (?, ?, ?, ?, ?, ?, 'SUCCEEDED', ?)
                """, actorId, courseId, action, targetType, Long.toString(targetId),
                versionId == null ? null : Long.toString(versionId), traceId);
    }

    /** 清理已过期的 CSV 预检批次以控制内存占用。 */
    private void evictExpiredPreviews() {
        Instant now = Instant.now();
        previewBatches.entrySet().removeIf(e -> now.isAfter(e.getValue().expiresAt()));
    }

    /** 解析符合 RFC 4180 引号转义规则的 UTF-8 CSV 文本。 */
    private static List<List<String>> parseCsv(MultipartFile file) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(file.getInputStream(), StandardCharsets.UTF_8))) {
            StringBuilder all = new StringBuilder();
            char[] buf = new char[4096];
            int len;
            while ((len = reader.read(buf)) != -1) {
                all.append(buf, 0, len);
            }
            return parseCsvContent(all.toString());
        } catch (IOException ex) {
            throw new QuestionError(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "无法读取上传的 CSV 文件。");
        }
    }

    /** 按字符状态机解析 CSV 单元格，兼容带逗号与换行的引号字段。 */
    static List<List<String>> parseCsvContent(String text) {
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < text.length() && text.charAt(i + 1) == '"') {
                        cell.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    cell.append(ch);
                }
            } else {
                if (ch == '"') {
                    inQuotes = true;
                } else if (ch == ',') {
                    row.add(cell.toString());
                    cell.setLength(0);
                } else if (ch == '\r') {
                    if (i + 1 < text.length() && text.charAt(i + 1) == '\n') i++;
                    row.add(cell.toString());
                    rows.add(row);
                    row = new ArrayList<>();
                    cell.setLength(0);
                } else if (ch == '\n') {
                    row.add(cell.toString());
                    rows.add(row);
                    row = new ArrayList<>();
                    cell.setLength(0);
                } else {
                    cell.append(ch);
                }
            }
        }
        if (cell.length() > 0 || !row.isEmpty()) {
            row.add(cell.toString());
            rows.add(row);
        }
        return rows;
    }

    /** 校验并解析 CSV 中的正整数列。 */
    private static Long parseCsvLong(String raw, int rowNo, String field, List<QuestionData.CsvRowError> errors) {
        String s = raw == null ? "" : raw.strip();
        if (!s.matches("^[1-9][0-9]{0,18}$")) {
            errors.add(new QuestionData.CsvRowError(rowNo, field, "INVALID_ID", field + " 必须为有效的正整数标识。"));
            return null;
        }
        return Long.parseLong(s);
    }

    /** 规范化题干用于粗粒度疑似重复检测。 */
    private static String normalizeStem(String stem) {
        return stem == null ? "" : stem.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
    }

    /** 规范化可选筛选字符串参数。 */
    private static String normalizeNullable(String raw) {
        return raw == null || raw.isBlank() ? null : raw.strip().toUpperCase(Locale.ROOT);
    }

    /** 解析持久化在 JSON 列中的图片标识数组。 */
    List<String> parseIdList(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) return List.of();
        try {
            List<String> list = json.readValue(rawJson, new TypeReference<>() {});
            return list == null ? List.of() : list;
        } catch (Exception ex) {
            return List.of();
        }
    }

    /** 解析持久化在 JSON 列中的选项数组。 */
    List<QuestionData.OptionInput> parseOptions(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) return List.of();
        try {
            List<QuestionData.OptionInput> list = json.readValue(rawJson, new TypeReference<>() {});
            return list == null ? List.of() : list;
        } catch (Exception ex) {
            return List.of();
        }
    }

    /** 计算请求载荷的 SHA-256 摘要用于幂等冲突校验。 */
    private String digestJson(Object obj) {
        try {
            byte[] bytes = writeJson(obj).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** 将对象序列化为 JSON 字符串。 */
    private String writeJson(Object obj) {
        return json.writeValueAsString(obj);
    }

    /** 将 JSON 字符串反序列化为目标类型。 */
    private <T> T readJson(String raw, Class<T> type) {
        return json.readValue(raw, type);
    }

    /** 保存经过完整业务校验后的草稿持久化数据。 */
    private record ValidatedDraft(
            long chapterId, long knowledgePointId, String stem, String stemImagesJson,
            String optionsJson, String correctOptionKey, String explanation, String explanationImagesJson,
            String difficulty, String sourceNote, String licenseNote
    ) {}

    /** 保存内存中的短期 CSV 预检批次，与管理员、课程及有效期绑定。 */
    private record CsvPreviewBatch(
            String previewId, long actorId, long courseId, Instant expiresAt,
            boolean hasWarnings, List<ValidatedDraft> drafts
    ) {}

    /** 映射数据库查询得到的题目与版本行数据。 */
    private record DbQuestionRow(
            long questionId, long courseId, String originType, String availabilityStatus, Long currentVersionId,
            long versionId, int versionNo, int revision, long chapterId, String chapterTitle,
            long knowledgePointId, String knowledgePointTitle, String questionType, String stem,
            String stemImagesJson, String optionsJson, String correctOptionKey, String explanation,
            String explanationImagesJson, String difficulty, String sourceNote, String licenseNote,
            String reviewStatus, Instant updatedAt
    ) {}
}

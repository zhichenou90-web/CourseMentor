package com.example.backend.module.question;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/** 实现学生正式在线练习、幂等判分、错题归并、历史只读回看、学习统计及 AI 内部同口径只读查询。 */
@Service
public class StudentPracticeService {
    private static final int MAX_PAGE_SIZE = 100;
    private static final int LOW_SAMPLE_THRESHOLD = 3;

    private final JdbcTemplate db;
    private final QuestionAssetService assets;
    private final QuestionAdminService adminSupport;
    private final ObjectMapper json;

    /** 注入数据源、图片资产服务、题目序列化辅助与 JSON 处理器。 */
    public StudentPracticeService(
            JdbcTemplate db,
            QuestionAssetService assets,
            QuestionAdminService adminSupport,
            ObjectMapper json
    ) {
        this.db = db;
        this.assets = assets;
        this.adminSupport = adminSupport;
        this.json = json;
    }

    /** 查询已发布课程中的当前正式单选题列表（支持按题号精准定位，提交前绝不返回标准答案与解析）。 */
    public QuestionData.Page<QuestionData.ExerciseQuestionView> listExerciseQuestions(
            long courseId, Long chapterId, Long knowledgePointId, String difficulty, Long questionId, int page, int pageSize
    ) {
        requirePublishedCourse(courseId);
        int safePage = Math.max(1, page);
        int safeSize = Math.max(1, Math.min(pageSize, MAX_PAGE_SIZE));
        String cleanDiff = difficulty == null || difficulty.isBlank() ? null : difficulty.strip().toUpperCase(Locale.ROOT);

        String filter = """
                WHERE q.course_id = ? AND q.availability_status = 'ACTIVE'
                  AND v.review_status = 'APPROVED'
                  AND (? IS NULL OR v.chapter_id = ?)
                  AND (? IS NULL OR v.knowledge_point_id = ?)
                  AND (? IS NULL OR v.difficulty = ?)
                  AND (? IS NULL OR q.id = ?)
                """;
        Long total = db.queryForObject("""
                SELECT COUNT(*)
                FROM question q
                JOIN question_version v
                  ON v.course_id = q.course_id AND v.question_id = q.id AND v.id = q.current_version_id
                """ + filter, Long.class,
                courseId, chapterId, chapterId, knowledgePointId, knowledgePointId, cleanDiff, cleanDiff, questionId, questionId);
        long totalCount = total == null ? 0L : total;
        if (totalCount == 0L) {
            return new QuestionData.Page<>(List.of(), safePage, safeSize, 0L);
        }

        List<DbExerciseRow> rows = db.query("""
                SELECT q.id AS qid, v.id AS vid, v.chapter_id, ch.title AS chapter_title,
                  v.knowledge_point_id, kp.title AS kp_title, v.question_type, v.stem,
                  CAST(v.stem_images_json AS CHAR) AS stem_images_json,
                  CAST(v.options_json AS CHAR) AS options_json,
                  v.difficulty
                FROM question q
                JOIN question_version v
                  ON v.course_id = q.course_id AND v.question_id = q.id AND v.id = q.current_version_id
                JOIN chapter ch ON ch.course_id = v.course_id AND ch.id = v.chapter_id
                JOIN knowledge_point kp ON kp.course_id = v.course_id AND kp.id = v.knowledge_point_id
                """ + filter + " ORDER BY ch.sort_order, ch.id, kp.sort_order, kp.id, q.id LIMIT ? OFFSET ?",
                (rs, n) -> new DbExerciseRow(
                        rs.getLong("qid"), rs.getLong("vid"), rs.getLong("chapter_id"), rs.getString("chapter_title"),
                        rs.getLong("knowledge_point_id"), rs.getString("kp_title"), rs.getString("question_type"),
                        rs.getString("stem"), rs.getString("stem_images_json"), rs.getString("options_json"),
                        rs.getString("difficulty")
                ),
                courseId, chapterId, chapterId, knowledgePointId, knowledgePointId, cleanDiff, cleanDiff,
                questionId, questionId, safeSize, (safePage - 1L) * safeSize);

        List<String> assetIds = new ArrayList<>();
        for (DbExerciseRow r : rows) {
            assetIds.addAll(adminSupport.parseIdList(r.stemImagesJson()));
            for (var opt : adminSupport.parseOptions(r.optionsJson())) {
                if (opt.imageAssetId() != null) assetIds.add(opt.imageAssetId());
            }
        }
        Map<String, String> altMap = assets.loadAltTextsLenient(courseId, assetIds);
        List<QuestionData.ExerciseQuestionView> items = rows.stream().map(r -> new QuestionData.ExerciseQuestionView(
                Long.toString(r.questionId()),
                Long.toString(r.versionId()),
                Long.toString(r.chapterId()),
                r.chapterTitle(),
                Long.toString(r.knowledgePointId()),
                r.kpTitle(),
                r.questionType(),
                r.stem(),
                QuestionAdminService.toImageRefs(adminSupport.parseIdList(r.stemImagesJson()), altMap),
                QuestionAdminService.toOptionViews(adminSupport.parseOptions(r.optionsJson()), altMap),
                r.difficulty()
        )).toList();
        return new QuestionData.Page<>(items, safePage, safeSize, totalCount);
    }

    /** 提交学生正式作答，按幂等键防重，校验当前发布版本与选项合法性，判分并原子归并错题。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public QuestionData.AnswerResultView submitAnswer(
            long studentId, long courseId, QuestionData.AnswerSubmitRequest req, String idempotencyKey, String traceId
    ) {
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 128) {
            throw QuestionError.missingIdempotencyKey();
        }
        // 在检查幂等回执前先串行锁定本人用户行，防止同键并发双击或超时重试撞唯一索引报错
        db.queryForList("SELECT id FROM app_user WHERE id = ? FOR UPDATE", Long.class, studentId);
        String scope = "course:" + courseId + ":answer";
        String digest = digestJson(req);
        List<String[]> existing = db.query("""
                SELECT request_digest, CAST(response_json AS CHAR)
                FROM operation_request
                WHERE actor_id = ? AND scope_key = ? AND operation_type = 'ANSWER_SUBMIT' AND request_key = ?
                """, (rs, n) -> new String[]{rs.getString(1), rs.getString(2)}, studentId, scope, idempotencyKey);
        if (!existing.isEmpty()) {
            if (!Objects.equals(existing.get(0)[0], digest)) throw QuestionError.idempotencyConflict();
            return json.readValue(existing.get(0)[1], QuestionData.AnswerResultView.class);
        }

        requirePublishedCourse(courseId);
        long questionId = QuestionAssetService.parsePositiveId(req.questionId());
        long versionId = QuestionAssetService.parsePositiveId(req.questionVersionId());

        List<DbPublishedQuestion> qRows = db.query("""
                SELECT q.id AS qid, q.availability_status, q.current_version_id,
                  v.id AS vid, v.review_status, CAST(v.options_json AS CHAR) AS options_json,
                  v.correct_option_key, v.explanation, CAST(v.explanation_images_json AS CHAR) AS explanation_images_json
                FROM question q
                LEFT JOIN question_version v
                  ON v.course_id = q.course_id AND v.question_id = q.id AND v.id = q.current_version_id
                WHERE q.course_id = ? AND q.id = ?
                """, (rs, n) -> new DbPublishedQuestion(
                rs.getLong("qid"), rs.getString("availability_status"), rs.getObject("current_version_id", Long.class),
                rs.getObject("vid", Long.class), rs.getString("review_status"), rs.getString("options_json"),
                rs.getString("correct_option_key"), rs.getString("explanation"), rs.getString("explanation_images_json")
        ), courseId, questionId);

        if (qRows.isEmpty()) throw QuestionError.notFound();
        DbPublishedQuestion q = qRows.get(0);
        if (!"ACTIVE".equals(q.availabilityStatus()) || q.currentVersionId() == null || !"APPROVED".equals(q.reviewStatus())) {
            throw new QuestionError(HttpStatus.CONFLICT, "VERSION_CONFLICT", "题目已下架或暂不可作答",
                    "该题目已下架或状态已变更，请刷新练习列表。");
        }
        if (!Objects.equals(q.currentVersionId(), versionId)) {
            throw new QuestionError(HttpStatus.CONFLICT, "VERSION_CONFLICT", "题目已更新版本",
                    "该题目已发布新版本，请重新加载题目后再提交答案。");
        }

        String selectedKey = req.selectedOptionKey().strip().toUpperCase(Locale.ROOT);
        List<QuestionData.OptionInput> options = adminSupport.parseOptions(q.optionsJson());
        boolean optionExists = options.stream().anyMatch(o -> o.key().equalsIgnoreCase(selectedKey));
        if (!optionExists) {
            throw new QuestionError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "所选答案不在该题有效选项范围内。");
        }

        boolean isCorrect = q.correctOptionKey().equalsIgnoreCase(selectedKey);
        Instant now = Instant.now();
        Timestamp nowTs = Timestamp.from(now);

        var keys = new GeneratedKeyHolder();
        db.update(conn -> {
            var ps = conn.prepareStatement("""
                    INSERT INTO answer_attempt(student_id, course_id, question_id, question_version_id,
                      selected_option_key, is_correct, submitted_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, studentId);
            ps.setLong(2, courseId);
            ps.setLong(3, questionId);
            ps.setLong(4, versionId);
            ps.setString(5, selectedKey);
            ps.setBoolean(6, isCorrect);
            ps.setTimestamp(7, nowTs);
            return ps;
        }, keys);
        long attemptId = Objects.requireNonNull(keys.getKey()).longValue();

        if (!isCorrect) {
            db.update("""
                    INSERT INTO wrong_question(student_id, course_id, question_id, wrong_count,
                      first_wrong_at, last_wrong_at, last_wrong_attempt_id)
                    VALUES (?, ?, ?, 1, ?, ?, ?)
                    ON DUPLICATE KEY UPDATE
                      wrong_count = wrong_count + 1,
                      last_wrong_at = VALUES(last_wrong_at),
                      last_wrong_attempt_id = VALUES(last_wrong_attempt_id)
                    """, studentId, courseId, questionId, nowTs, nowTs, attemptId);
        }

        List<String> expImgIds = adminSupport.parseIdList(q.explanationImagesJson());
        Map<String, String> altMap = assets.loadAltTextsLenient(courseId, expImgIds);
        QuestionData.AnswerResultView view = new QuestionData.AnswerResultView(
                Long.toString(attemptId),
                Long.toString(questionId),
                Long.toString(versionId),
                now,
                selectedKey,
                isCorrect,
                q.correctOptionKey(),
                q.explanation(),
                QuestionAdminService.toImageRefs(expImgIds, altMap)
        );

        try {
            db.update("""
                    INSERT INTO operation_request(actor_id, scope_key, operation_type, request_key, request_digest,
                      status, result_resource_id, response_json)
                    VALUES (?, ?, 'ANSWER_SUBMIT', ?, ?, 'SUCCEEDED', ?, ?)
                    """, studentId, scope, idempotencyKey, digest, Long.toString(attemptId), json.writeValueAsString(view));
        } catch (DuplicateKeyException ex) {
            throw QuestionError.idempotencyConflict();
        }
        db.update("""
                INSERT INTO audit_event(actor_id, course_id, action, target_type, target_id, target_version_id, result_status, trace_id)
                VALUES (?, ?, 'ANSWER_SUBMIT', 'ANSWER_ATTEMPT', ?, ?, 'SUCCEEDED', ?)
                """, studentId, courseId, Long.toString(attemptId), Long.toString(versionId), traceId);
        return view;
    }

    /** 幂等收藏指定已发布课程到「我的课程」（草稿、已下架或不存在课程统一返回 404）。 */
    @Transactional
    public QuestionData.CourseBookmarkView bookmarkCourse(long studentId, long courseId) {
        requirePublishedCourse(courseId);
        Instant now = Instant.now();
        Timestamp ts = Timestamp.from(now);
        db.update("""
                INSERT INTO student_course_bookmark(student_id, course_id, created_at, updated_at)
                VALUES (?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE updated_at = VALUES(updated_at)
                """, studentId, courseId, ts, ts);
        return new QuestionData.CourseBookmarkView(Long.toString(courseId), true, now);
    }

    /** 幂等取消收藏课程（仅移出收藏，不影响既有答题、错题、对话或学习计划记录）。 */
    @Transactional
    public void unbookmarkCourse(long studentId, long courseId) {
        db.update("DELETE FROM student_course_bookmark WHERE student_id = ? AND course_id = ?", studentId, courseId);
    }

    /** 列出本人有学习记录（收藏、答题、会话或计划）的课程摘要，包含已下架课程与只读标记。 */
    public QuestionData.Page<QuestionData.LearningCourseView> learningCourses(
            long studentId, String status, int page, int pageSize
    ) {
        return learningCourses(studentId, status, null, page, pageSize);
    }

    /** 按可选状态与关键词列出本人有学习记录（收藏、答题、会话或计划）的课程摘要，包含已下架课程与只读标记。 */
    public QuestionData.Page<QuestionData.LearningCourseView> learningCourses(
            long studentId, String status, String keyword, int page, int pageSize
    ) {
        int safePage = Math.max(1, page);
        int safeSize = Math.max(1, Math.min(pageSize, MAX_PAGE_SIZE));
        String cleanStatus = status == null || status.isBlank() ? null : status.strip().toUpperCase(Locale.ROOT);
        String cleanKeyword = keyword == null || keyword.isBlank() ? null : keyword.strip();

        String baseSql = """
                FROM course c
                WHERE (? IS NULL OR c.status = ?)
                  AND (? IS NULL
                       OR LOCATE(?, c.title) > 0
                       OR LOCATE(?, COALESCE(c.description, '')) > 0
                       OR LOCATE(?, c.course_code) > 0)
                  AND (
                    EXISTS (SELECT 1 FROM answer_attempt a WHERE a.student_id = ? AND a.course_id = c.id)
                    OR EXISTS (SELECT 1 FROM chat_conversation cc WHERE cc.student_id = ? AND cc.course_id = c.id)
                    OR EXISTS (SELECT 1 FROM learning_plan lp WHERE lp.student_id = ? AND lp.course_id = c.id)
                    OR EXISTS (SELECT 1 FROM student_course_bookmark sb WHERE sb.student_id = ? AND sb.course_id = c.id)
                  )
                """;
        Long total = db.queryForObject("SELECT COUNT(*) " + baseSql, Long.class,
                cleanStatus, cleanStatus,
                cleanKeyword, cleanKeyword, cleanKeyword, cleanKeyword,
                studentId, studentId, studentId, studentId);
        long totalCount = total == null ? 0L : total;
        if (totalCount == 0L) {
            return new QuestionData.Page<>(List.of(), safePage, safeSize, 0L);
        }

        List<QuestionData.LearningCourseView> items = db.query("""
                SELECT c.id, c.title, c.description, c.status,
                  (SELECT COUNT(*) FROM answer_attempt a WHERE a.student_id = ? AND a.course_id = c.id) AS attempt_cnt,
                  (SELECT COUNT(*) FROM wrong_question w WHERE w.student_id = ? AND w.course_id = c.id) AS wrong_cnt,
                  EXISTS (SELECT 1 FROM student_course_bookmark sb WHERE sb.student_id = ? AND sb.course_id = c.id) AS is_bookmarked,
                  (SELECT COUNT(*) FROM chapter ch WHERE ch.course_id = c.id AND ch.status = 'ACTIVE') AS chapter_count,
                  GREATEST(
                    COALESCE((SELECT MAX(a.submitted_at) FROM answer_attempt a WHERE a.student_id = ? AND a.course_id = c.id), '1970-01-01'),
                    COALESCE((SELECT MAX(cc.last_activity_at) FROM chat_conversation cc WHERE cc.student_id = ? AND cc.course_id = c.id), '1970-01-01'),
                    COALESCE((SELECT MAX(lp.updated_at) FROM learning_plan lp WHERE lp.student_id = ? AND lp.course_id = c.id), '1970-01-01'),
                    COALESCE((SELECT sb.updated_at FROM student_course_bookmark sb WHERE sb.student_id = ? AND sb.course_id = c.id), '1970-01-01')
                  ) AS last_act
                """ + baseSql + " ORDER BY last_act DESC, c.id DESC LIMIT ? OFFSET ?",
                (rs, n) -> {
                    String st = rs.getString("status");
                    Timestamp ts = rs.getTimestamp("last_act");
                    Instant last = ts == null || ts.toInstant().getEpochSecond() <= 0 ? null : ts.toInstant();
                    return new QuestionData.LearningCourseView(
                            rs.getString("id"),
                            rs.getString("title"),
                            rs.getString("description"),
                            st,
                            !"PUBLISHED".equals(st),
                            rs.getLong("attempt_cnt"),
                            rs.getLong("wrong_cnt"),
                            last,
                            rs.getBoolean("is_bookmarked"),
                            rs.getLong("chapter_count")
                    );
                },
                studentId, studentId, studentId,
                studentId, studentId, studentId, studentId,
                cleanStatus, cleanStatus,
                cleanKeyword, cleanKeyword, cleanKeyword, cleanKeyword,
                studentId, studentId, studentId, studentId,
                safeSize, (safePage - 1L) * safeSize);
        return new QuestionData.Page<>(items, safePage, safeSize, totalCount);
    }

    /** 查询本人指定课程的历史作答记录，课程或题目下架时自动降级为只读个人摘要（草稿课程返回 404）。 */
    public QuestionData.Page<QuestionData.AnswerHistoryView> answerHistory(
            long studentId, long courseId, Instant from, Instant to, int page, int pageSize
    ) {
        String courseStatus = loadCourseStatus(courseId);
        if (courseStatus == null || "DRAFT".equals(courseStatus)) throw QuestionError.notFound();
        boolean coursePublished = "PUBLISHED".equals(courseStatus);
        int safePage = Math.max(1, page);
        int safeSize = Math.max(1, Math.min(pageSize, MAX_PAGE_SIZE));
        Timestamp fromTs = from == null ? null : Timestamp.from(from);
        Timestamp toTs = to == null ? null : Timestamp.from(to);

        String filter = """
                WHERE a.student_id = ? AND a.course_id = ?
                  AND (? IS NULL OR a.submitted_at >= ?)
                  AND (? IS NULL OR a.submitted_at < ?)
                """;
        Long total = db.queryForObject("SELECT COUNT(*) FROM answer_attempt a " + filter, Long.class,
                studentId, courseId, fromTs, fromTs, toTs, toTs);
        long totalCount = total == null ? 0L : total;
        if (totalCount == 0L) {
            return new QuestionData.Page<>(List.of(), safePage, safeSize, 0L);
        }

        List<QuestionData.AnswerHistoryView> items = db.query("""
                SELECT a.id AS attempt_id, a.question_id, a.question_version_id, a.selected_option_key,
                  a.is_correct, a.submitted_at,
                  v.chapter_id, ch.title AS chapter_title, v.knowledge_point_id, kp.title AS kp_title,
                  v.stem, v.correct_option_key, v.explanation,
                  q.availability_status, q.current_version_id
                FROM answer_attempt a
                JOIN question q ON q.course_id = a.course_id AND q.id = a.question_id
                JOIN question_version v ON v.course_id = a.course_id AND v.question_id = a.question_id AND v.id = a.question_version_id
                JOIN chapter ch ON ch.course_id = v.course_id AND ch.id = v.chapter_id
                JOIN knowledge_point kp ON kp.course_id = v.course_id AND kp.id = v.knowledge_point_id
                """ + filter + " ORDER BY a.submitted_at DESC, a.id DESC LIMIT ? OFFSET ?",
                (rs, n) -> {
                    boolean qActive = "ACTIVE".equals(rs.getString("availability_status"))
                            && rs.getObject("current_version_id", Long.class) != null;
                    boolean accessible = coursePublished && qActive;
                    return new QuestionData.AnswerHistoryView(
                            rs.getString("attempt_id"),
                            rs.getString("question_id"),
                            rs.getString("question_version_id"),
                            rs.getString("chapter_id"),
                            rs.getString("chapter_title"),
                            rs.getString("knowledge_point_id"),
                            rs.getString("kp_title"),
                            rs.getString("selected_option_key"),
                            rs.getBoolean("is_correct"),
                            rs.getTimestamp("submitted_at").toInstant(),
                            accessible,
                            accessible ? rs.getString("stem") : null,
                            accessible ? rs.getString("correct_option_key") : null,
                            accessible ? rs.getString("explanation") : null
                    );
                },
                studentId, courseId, fromTs, fromTs, toTs, toTs, safeSize, (safePage - 1L) * safeSize);
        return new QuestionData.Page<>(items, safePage, safeSize, totalCount);
    }

    /** 查询本人指定课程的错题本（按学生+课程+题目归并，保留最近作答版本与错题次数，草稿课程返回 404）。 */
    public QuestionData.Page<QuestionData.WrongQuestionView> wrongQuestions(
            long studentId, long courseId, Long chapterId, Long knowledgePointId,
            Instant from, Instant to, int page, int pageSize
    ) {
        String courseStatus = loadCourseStatus(courseId);
        if (courseStatus == null || "DRAFT".equals(courseStatus)) throw QuestionError.notFound();
        boolean coursePublished = "PUBLISHED".equals(courseStatus);
        int safePage = Math.max(1, page);
        int safeSize = Math.max(1, Math.min(pageSize, MAX_PAGE_SIZE));
        Timestamp fromTs = from == null ? null : Timestamp.from(from);
        Timestamp toTs = to == null ? null : Timestamp.from(to);

        String filter = """
                WHERE w.student_id = ? AND w.course_id = ?
                  AND (? IS NULL OR v.chapter_id = ?)
                  AND (? IS NULL OR v.knowledge_point_id = ?)
                  AND (? IS NULL OR w.last_wrong_at >= ?)
                  AND (? IS NULL OR w.last_wrong_at < ?)
                """;
        Long total = db.queryForObject("""
                SELECT COUNT(*)
                FROM wrong_question w
                JOIN answer_attempt a
                  ON a.student_id = w.student_id AND a.course_id = w.course_id
                  AND a.question_id = w.question_id AND a.id = w.last_wrong_attempt_id
                JOIN question_version v
                  ON v.course_id = a.course_id AND v.question_id = a.question_id AND v.id = a.question_version_id
                """ + filter, Long.class,
                studentId, courseId, chapterId, chapterId, knowledgePointId, knowledgePointId,
                fromTs, fromTs, toTs, toTs);
        long totalCount = total == null ? 0L : total;
        if (totalCount == 0L) {
            return new QuestionData.Page<>(List.of(), safePage, safeSize, 0L);
        }

        List<DbWrongRow> rows = db.query("""
                SELECT w.question_id, w.wrong_count, w.first_wrong_at, w.last_wrong_at,
                  a.question_version_id, a.selected_option_key,
                  v.chapter_id, ch.title AS chapter_title, v.knowledge_point_id, kp.title AS kp_title,
                  v.stem, CAST(v.stem_images_json AS CHAR) AS stem_images_json,
                  CAST(v.options_json AS CHAR) AS options_json,
                  v.correct_option_key, v.explanation,
                  CAST(v.explanation_images_json AS CHAR) AS explanation_images_json,
                  v.difficulty, q.availability_status, q.current_version_id
                FROM wrong_question w
                JOIN answer_attempt a
                  ON a.student_id = w.student_id AND a.course_id = w.course_id
                  AND a.question_id = w.question_id AND a.id = w.last_wrong_attempt_id
                JOIN question q ON q.course_id = w.course_id AND q.id = w.question_id
                JOIN question_version v
                  ON v.course_id = a.course_id AND v.question_id = a.question_id AND v.id = a.question_version_id
                JOIN chapter ch ON ch.course_id = v.course_id AND ch.id = v.chapter_id
                JOIN knowledge_point kp ON kp.course_id = v.course_id AND kp.id = v.knowledge_point_id
                """ + filter + " ORDER BY w.last_wrong_at DESC, w.question_id DESC LIMIT ? OFFSET ?",
                (rs, n) -> new DbWrongRow(
                        rs.getLong("question_id"), rs.getLong("question_version_id"),
                        rs.getLong("chapter_id"), rs.getString("chapter_title"),
                        rs.getLong("knowledge_point_id"), rs.getString("kp_title"),
                        rs.getInt("wrong_count"), rs.getTimestamp("first_wrong_at").toInstant(),
                        rs.getTimestamp("last_wrong_at").toInstant(), rs.getString("selected_option_key"),
                        rs.getString("stem"), rs.getString("stem_images_json"), rs.getString("options_json"),
                        rs.getString("correct_option_key"), rs.getString("explanation"),
                        rs.getString("explanation_images_json"), rs.getString("difficulty"),
                        "ACTIVE".equals(rs.getString("availability_status"))
                                && rs.getObject("current_version_id", Long.class) != null
                ),
                studentId, courseId, chapterId, chapterId, knowledgePointId, knowledgePointId,
                fromTs, fromTs, toTs, toTs, safeSize, (safePage - 1L) * safeSize);

        List<String> assetIds = new ArrayList<>();
        if (coursePublished) {
            for (DbWrongRow r : rows) {
                if (!r.questionActive()) continue;
                assetIds.addAll(adminSupport.parseIdList(r.stemImagesJson()));
                assetIds.addAll(adminSupport.parseIdList(r.explanationImagesJson()));
                for (var opt : adminSupport.parseOptions(r.optionsJson())) {
                    if (opt.imageAssetId() != null) assetIds.add(opt.imageAssetId());
                }
            }
        }
        Map<String, String> altMap = assets.loadAltTextsLenient(courseId, assetIds);

        List<QuestionData.WrongQuestionView> items = rows.stream().map(r -> {
            boolean accessible = coursePublished && r.questionActive();
            return new QuestionData.WrongQuestionView(
                    Long.toString(r.questionId()),
                    Long.toString(r.versionId()),
                    Long.toString(r.chapterId()),
                    r.chapterTitle(),
                    Long.toString(r.knowledgePointId()),
                    r.kpTitle(),
                    r.wrongCount(),
                    r.firstWrongAt(),
                    r.lastWrongAt(),
                    r.lastSelectedOptionKey(),
                    accessible,
                    accessible ? r.stem() : null,
                    accessible ? QuestionAdminService.toImageRefs(adminSupport.parseIdList(r.stemImagesJson()), altMap) : List.of(),
                    accessible ? QuestionAdminService.toOptionViews(adminSupport.parseOptions(r.optionsJson()), altMap) : List.of(),
                    accessible ? r.correctOptionKey() : null,
                    accessible ? r.explanation() : null,
                    accessible ? QuestionAdminService.toImageRefs(adminSupport.parseIdList(r.explanationImagesJson()), altMap) : List.of(),
                    r.difficulty()
            );
        }).toList();
        return new QuestionData.Page<>(items, safePage, safeSize, totalCount);
    }

    /** 计算本人在指定课程的学习统计（学生端与 FastAPI 学情分析工具共享此权威口径，草稿课程返回 404）。 */
    public QuestionData.LearningStatsView statistics(
            long studentId, long courseId, Instant from, Instant to, Long chapterId, Long knowledgePointId
    ) {
        String courseStatus = loadCourseStatus(courseId);
        if (courseStatus == null || "DRAFT".equals(courseStatus)) throw QuestionError.notFound();
        Timestamp fromTs = from == null ? null : Timestamp.from(from);
        Timestamp toTs = to == null ? null : Timestamp.from(to);

        List<QuestionData.KnowledgePointStatView> kpStats = db.query("""
                SELECT v.knowledge_point_id, v.chapter_id, ch.title AS chapter_title, kp.title AS kp_title,
                  COUNT(*) AS attempts,
                  SUM(CASE WHEN a.is_correct = 1 THEN 1 ELSE 0 END) AS correct_cnt,
                  SUM(CASE WHEN a.is_correct = 0 THEN 1 ELSE 0 END) AS wrong_cnt
                FROM answer_attempt a
                JOIN question_version v
                  ON v.course_id = a.course_id AND v.question_id = a.question_id AND v.id = a.question_version_id
                JOIN chapter ch ON ch.course_id = v.course_id AND ch.id = v.chapter_id
                JOIN knowledge_point kp ON kp.course_id = v.course_id AND kp.id = v.knowledge_point_id
                WHERE a.student_id = ? AND a.course_id = ?
                  AND (? IS NULL OR a.submitted_at >= ?)
                  AND (? IS NULL OR a.submitted_at < ?)
                  AND (? IS NULL OR v.chapter_id = ?)
                  AND (? IS NULL OR v.knowledge_point_id = ?)
                GROUP BY v.knowledge_point_id, v.chapter_id, ch.title, kp.title
                ORDER BY wrong_cnt DESC, attempts DESC, v.knowledge_point_id ASC
                """, (rs, n) -> {
            long attempts = rs.getLong("attempts");
            long correct = rs.getLong("correct_cnt");
            long wrong = rs.getLong("wrong_cnt");
            Double acc = attempts == 0 ? null : round4((double) correct / attempts);
            String sample = attempts == 0 ? "NO_DATA" : (attempts < LOW_SAMPLE_THRESHOLD ? "LOW_SAMPLE" : "SUFFICIENT");
            return new QuestionData.KnowledgePointStatView(
                    rs.getString("knowledge_point_id"),
                    rs.getString("chapter_id"),
                    rs.getString("chapter_title"),
                    rs.getString("kp_title"),
                    attempts,
                    correct,
                    wrong,
                    acc,
                    sample
            );
        }, studentId, courseId, fromTs, fromTs, toTs, toTs, chapterId, chapterId, knowledgePointId, knowledgePointId);

        long totalAttempts = 0;
        long totalCorrect = 0;
        long totalWrong = 0;
        for (var kp : kpStats) {
            totalAttempts += kp.validAttempts();
            totalCorrect += kp.correctCount();
            totalWrong += kp.wrongCount();
        }
        Double overallAccuracy = totalAttempts == 0 ? null : round4((double) totalCorrect / totalAttempts);
        return new QuestionData.LearningStatsView(
                Long.toString(courseId), from, to, totalAttempts, totalCorrect, totalWrong, overallAccuracy, kpStats
        );
    }

    /** 为 FastAPI 在线错题工具提供最小化本人错题摘要（不含标准答案与完整解析，仅附简短图片说明）。 */
    public List<QuestionData.WrongQuestionAgentSummary> wrongQuestionSummariesForAgent(
            long studentId, long courseId, Instant from, Instant to, Long knowledgePointId, int limit
    ) {
        int safeLimit = Math.max(1, Math.min(limit, 50));
        var page = wrongQuestions(studentId, courseId, null, knowledgePointId, from, to, 1, safeLimit);
        List<QuestionData.WrongQuestionAgentSummary> out = new ArrayList<>();
        for (var item : page.items()) {
            String preview = null;
            if (item.stem() != null) {
                String clean = item.stem().replaceAll("\\s+", " ").strip();
                preview = clean.length() <= 120 ? clean : clean.substring(0, 120) + "...";
            }
            List<String> alts = new ArrayList<>();
            for (var img : item.stemImages()) {
                if (img.altText() != null && !img.altText().isBlank()) alts.add(img.altText());
            }
            for (var opt : item.options()) {
                if (opt.imageAltText() != null && !opt.imageAltText().isBlank()) alts.add(opt.imageAltText());
            }
            out.add(new QuestionData.WrongQuestionAgentSummary(
                    item.questionId(),
                    item.chapterId(),
                    item.chapterTitle(),
                    item.knowledgePointId(),
                    item.knowledgePointTitle(),
                    item.wrongCount(),
                    item.lastWrongAt(),
                    preview,
                    alts
            ));
        }
        return out;
    }

    /** 为 FastAPI 在线工具提供指定课程的启用教学目录（章节与知识点）。 */
    public List<QuestionData.OutlineChapterView> courseOutlineForAgent(long courseId, Long chapterId) {
        requirePublishedCourse(courseId);
        Map<Long, List<QuestionData.OutlinePointView>> pointsByChapter = new LinkedHashMap<>();
        db.query("""
                SELECT p.chapter_id, p.id, p.title, COUNT(q.id) AS published_count
                FROM knowledge_point p
                LEFT JOIN question_version v ON v.course_id=p.course_id AND v.knowledge_point_id=p.id
                  AND v.chapter_id=p.chapter_id AND v.review_status='APPROVED'
                LEFT JOIN question q ON q.course_id=v.course_id AND q.id=v.question_id
                  AND q.current_version_id=v.id AND q.availability_status='ACTIVE'
                WHERE p.course_id = ? AND p.status = 'ACTIVE' AND (? IS NULL OR p.chapter_id = ?)
                GROUP BY p.chapter_id, p.id, p.title, p.sort_order
                ORDER BY p.sort_order, p.id
                """, rs -> {
            long chId = rs.getLong("chapter_id");
            pointsByChapter.computeIfAbsent(chId, k -> new ArrayList<>())
                    .add(new QuestionData.OutlinePointView(rs.getString("id"), rs.getString("title"),
                            rs.getLong("published_count")));
        }, courseId, chapterId, chapterId);

        return db.query("""
                SELECT id, title, sort_order
                FROM chapter
                WHERE course_id = ? AND status = 'ACTIVE' AND (? IS NULL OR id = ?)
                ORDER BY sort_order, id
                """, (rs, n) -> {
            long chId = rs.getLong("id");
            return new QuestionData.OutlineChapterView(
                    Long.toString(chId), rs.getString("title"), rs.getInt("sort_order"),
                    pointsByChapter.getOrDefault(chId, List.of()));
        }, courseId, chapterId, chapterId);
    }

    /** 校验课程存在且已发布；已下架返回 409 COURSE_UNAVAILABLE，草稿或不存在返回 404。 */
    private void requirePublishedCourse(long courseId) {
        String status = loadCourseStatus(courseId);
        if (status == null || "DRAFT".equals(status)) throw QuestionError.notFound();
        if (!"PUBLISHED".equals(status)) {
            throw new QuestionError(HttpStatus.CONFLICT, "COURSE_UNAVAILABLE", "该课程当前不可访问",
                    "该课程已下架，无法发起新的练习或作答；可前往「我的学习」查看历史记录。");
        }
    }

    /** 查询课程状态，不存在返回 null。 */
    private String loadCourseStatus(long courseId) {
        List<String> rows = db.queryForList("SELECT status FROM course WHERE id = ?", String.class, courseId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 对请求体做 SHA-256 摘要用于幂等冲突判定。 */
    private String digestJson(Object payload) {
        try {
            byte[] bytes = json.writeValueAsString(payload).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** 将浮点正确率保留四位小数。 */
    private static double round4(double value) {
        return Math.round(value * 10000.0) / 10000.0;
    }

    /** 映射学生正式练习查询行。 */
    private record DbExerciseRow(
            long questionId, long versionId, long chapterId, String chapterTitle,
            long knowledgePointId, String kpTitle, String questionType, String stem,
            String stemImagesJson, String optionsJson, String difficulty
    ) {}

    /** 映射判分所需的已发布题目状态行。 */
    private record DbPublishedQuestion(
            long questionId, String availabilityStatus, Long currentVersionId, Long versionId,
            String reviewStatus, String optionsJson, String correctOptionKey, String explanation,
            String explanationImagesJson
    ) {}

    /** 映射错题本联查行。 */
    private record DbWrongRow(
            long questionId, long versionId, long chapterId, String chapterTitle,
            long knowledgePointId, String kpTitle, int wrongCount, Instant firstWrongAt,
            Instant lastWrongAt, String lastSelectedOptionKey, String stem, String stemImagesJson,
            String optionsJson, String correctOptionKey, String explanation, String explanationImagesJson,
            String difficulty, boolean questionActive
    ) {}
}

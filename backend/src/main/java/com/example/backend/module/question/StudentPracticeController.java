package com.example.backend.module.question;

import com.example.backend.common.api.ApiResponse;
import com.example.backend.common.web.RequestIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.time.Instant;
import java.time.format.DateTimeParseException;

/** 提供学生正式练习、受权题目图片读取、幂等判分、个人历史、错题本与学习统计公开接口。 */
@RestController
@RequestMapping("/api/v1")
class StudentPracticeController {
    private final StudentPracticeService practice;
    private final QuestionAssetService assets;

    /** 注入学生练习与统计服务及题库图片鉴权服务。 */
    StudentPracticeController(StudentPracticeService practice, QuestionAssetService assets) {
        this.practice = practice;
        this.assets = assets;
    }

    /** 按课程及可选章节、知识点、难度或指定题号分页获取当前已发布的正式单选题。 */
    @GetMapping("/courses/{courseId}/exercise-questions")
    ApiResponse<QuestionData.Page<QuestionData.ExerciseQuestionView>> listExerciseQuestions(
            @PathVariable long courseId,
            @RequestParam(required = false) Long chapterId,
            @RequestParam(required = false) Long knowledgePointId,
            @RequestParam(required = false) String difficulty,
            @RequestParam(required = false) Long questionId,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize,
            HttpServletRequest request
    ) {
        return ApiResponse.of(
                practice.listExerciseQuestions(courseId, chapterId, knowledgePointId, difficulty, questionId, page, pageSize),
                RequestIdFilter.currentRequestId(request));
    }

    /** 校验课程与当前或本人历史已发布题目引用后返回受控题库配图。 */
    @GetMapping("/courses/{courseId}/question-assets/{assetId}")
    ResponseEntity<Resource> getQuestionAsset(
            @PathVariable long courseId,
            @PathVariable long assetId,
            Principal student
    ) {
        var res = assets.loadForStudent(Long.parseLong(student.getName()), courseId, assetId);
        return ResponseEntity.ok()
                .contentType(res.mediaType())
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline")
                .header("X-Content-Type-Options", "nosniff")
                .header("Content-Security-Policy", "default-src 'none'")
                .body(res.resource());
    }

    /** 提交学生正式单选题作答并返回判分、标准答案及解析（强制幂等防重）。 */
    @PostMapping("/courses/{courseId}/answer-attempts")
    ResponseEntity<ApiResponse<QuestionData.AnswerResultView>> submitAnswer(
            @PathVariable long courseId,
            @Valid @RequestBody QuestionData.AnswerSubmitRequest body,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            Principal student,
            HttpServletRequest request
    ) {
        String traceId = RequestIdFilter.currentRequestId(request);
        var view = practice.submitAnswer(Long.parseLong(student.getName()), courseId, body, idempotencyKey, traceId);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(view, traceId));
    }

    /** 列出本人有学习记录（收藏、答题、会话或计划）的课程摘要，包含已下架课程与关键词筛选。 */
    @GetMapping("/me/learning-courses")
    ApiResponse<QuestionData.Page<QuestionData.LearningCourseView>> learningCourses(
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize,
            Principal student,
            HttpServletRequest request
    ) {
        if (keyword != null && keyword.length() > 128) {
            throw new QuestionError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "搜索关键词不能超过 128 个字符。");
        }
        return ApiResponse.of(
                practice.learningCourses(Long.parseLong(student.getName()), status, keyword, page, pageSize),
                RequestIdFilter.currentRequestId(request));
    }

    /** 幂等收藏指定已发布课程到「我的课程」。 */
    @PutMapping("/me/courses/{courseId}/bookmark")
    ApiResponse<QuestionData.CourseBookmarkView> bookmarkCourse(
            @PathVariable long courseId,
            Principal student,
            HttpServletRequest request
    ) {
        return ApiResponse.of(
                practice.bookmarkCourse(Long.parseLong(student.getName()), courseId),
                RequestIdFilter.currentRequestId(request));
    }

    /** 幂等移出本人收藏的课程（不影响历史学习记录）。 */
    @DeleteMapping("/me/courses/{courseId}/bookmark")
    ResponseEntity<Void> unbookmarkCourse(
            @PathVariable long courseId,
            Principal student
    ) {
        practice.unbookmarkCourse(Long.parseLong(student.getName()), courseId);
        return ResponseEntity.noContent().build();
    }

    /** 查询本人在指定课程的历史作答记录，课程下架时保留个人作答摘要。 */
    @GetMapping("/me/courses/{courseId}/answer-attempts")
    ApiResponse<QuestionData.Page<QuestionData.AnswerHistoryView>> answerHistory(
            @PathVariable long courseId,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize,
            Principal student,
            HttpServletRequest request
    ) {
        return ApiResponse.of(
                practice.answerHistory(Long.parseLong(student.getName()), courseId, parseInstant(from), parseInstant(to), page, pageSize),
                RequestIdFilter.currentRequestId(request));
    }

    /** 查询本人在指定课程的错题本，按题目归并并校验当前可用性。 */
    @GetMapping("/me/courses/{courseId}/wrong-questions")
    ApiResponse<QuestionData.Page<QuestionData.WrongQuestionView>> wrongQuestions(
            @PathVariable long courseId,
            @RequestParam(required = false) Long chapterId,
            @RequestParam(required = false) Long knowledgePointId,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize,
            Principal student,
            HttpServletRequest request
    ) {
        return ApiResponse.of(
                practice.wrongQuestions(Long.parseLong(student.getName()), courseId, chapterId, knowledgePointId,
                        parseInstant(from), parseInstant(to), page, pageSize),
                RequestIdFilter.currentRequestId(request));
    }

    /** 查询本人在指定课程的学习统计及按知识点聚合的作答表现。 */
    @GetMapping("/me/courses/{courseId}/statistics")
    ApiResponse<QuestionData.LearningStatsView> statistics(
            @PathVariable long courseId,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(required = false) Long chapterId,
            Principal student,
            HttpServletRequest request
    ) {
        return ApiResponse.of(
                practice.statistics(Long.parseLong(student.getName()), courseId, parseInstant(from), parseInstant(to), chapterId, null),
                RequestIdFilter.currentRequestId(request));
    }

    /** 解析可选的 RFC 3339 时间参数，格式错误时返回 422。 */
    private static Instant parseInstant(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return Instant.parse(raw.strip());
        } catch (DateTimeParseException ex) {
            throw new QuestionError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "时间范围参数格式无效，请使用 ISO-8601 时间。");
        }
    }
}

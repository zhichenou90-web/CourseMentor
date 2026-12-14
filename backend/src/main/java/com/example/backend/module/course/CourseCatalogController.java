package com.example.backend.module.course;

import com.example.backend.common.api.ApiResponse;
import com.example.backend.common.api.GlobalExceptionHandler;
import com.example.backend.common.web.RequestIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import com.fasterxml.jackson.annotation.JsonSetter;

import java.net.URI;
import java.security.Principal;
import java.util.Locale;
import java.util.Set;

/** 提供管理员课程维护和学生课程查询的 HTTP 接口。 */
@RestController
@RequestMapping("/api/v1")
class CourseCatalogController {

    private final CourseCatalogService courses;

    /** 接收用于读写课程目录的业务服务。 */
    CourseCatalogController(CourseCatalogService courses) {
        this.courses = courses;
    }

    /** 接收新建草稿课程的名称和简介。 */
    record CreateCourse(@NotBlank @Size(max = 128) String title, @Size(max = 4000) String description) {}
    /** 接收课程更新字段和编辑所基于的修订号。 */
    static class EditCourse {
        @Size(max = 128)
        public String title;
        @NotNull @Positive
        public Integer expectedRevision;
        @Size(max = 4000)
        private String description;
        private boolean hasDescription;

        /** 记录简介字段在请求中出现，区分省略与显式清空。 */
        @JsonSetter("description")
        public void setDescription(String description) {
            this.description = description;
            this.hasDescription = true;
        }
    }
    /** 接收新建课程章节的名称与排序值。 */
    record CreateChapter(@NotBlank @Size(max = 128) String title, @NotNull @PositiveOrZero Integer sortOrder) {}
    /** 接收章节编辑的可选字段和旧修订号。 */
    record EditChapter(@Size(max = 128) String title, @PositiveOrZero Integer sortOrder, Boolean enabled,
                       @NotNull @Positive Integer expectedRevision) {}
    /** 接收新建知识点的名称。 */
    record CreatePoint(@NotBlank @Size(max = 128) String title) {}
    /** 接收知识点编辑字段和旧修订号。 */
    record EditPoint(@Size(max = 128) String title, Boolean enabled, @NotNull @Positive Integer expectedRevision) {}
    /** 接收发布课程所基于的修订号。 */
    record Publish(@NotNull @Positive Integer expectedRevision) {}
    /** 接收下架课程所基于的修订号及可选原因。 */
    record Unpublish(@NotNull @Positive Integer expectedRevision, @Size(max = 500) String reason) {}

    /** 按关键词和分页返回学生可见的已发布课程。 */
    @GetMapping("/courses")
    ApiResponse<?> studentList(@RequestParam(required = false) String keyword,
                               @RequestParam(defaultValue = "1") int page,
                               @RequestParam(defaultValue = "20") int pageSize, HttpServletRequest request) {
        validatePage(page, pageSize, keyword);
        return response(courses.studentList(keyword, page, pageSize), request);
    }

    /** 返回指定已发布课程的学生目录。 */
    @GetMapping("/courses/{courseId}")
    ApiResponse<?> studentDetail(@PathVariable long courseId, HttpServletRequest request) {
        return response(courses.studentDetail(courseId), request);
    }

    /** 按状态及关键词查询管理员可维护的课程。 */
    @GetMapping("/admin/courses")
    ApiResponse<?> adminList(@RequestParam(required = false) String keyword,
                             @RequestParam(required = false) String status,
                             @RequestParam(defaultValue = "1") int page,
                             @RequestParam(defaultValue = "20") int pageSize, HttpServletRequest request) {
        validatePage(page, pageSize, keyword);
        if (status != null && !Set.of("DRAFT", "PUBLISHED", "UNPUBLISHED").contains(status)) {
            throw invalid("请选择有效的课程状态。");
        }
        return response(courses.adminList(status, keyword, page, pageSize), request);
    }

    /** 返回课程目录、修订号和已发布内容数量。 */
    @GetMapping("/admin/courses/{courseId}")
    ApiResponse<?> adminDetail(@PathVariable long courseId, HttpServletRequest request) {
        return response(courses.adminDetail(courseId), request);
    }

    /** 新建草稿课程，并返回其详情地址。 */
    @PostMapping("/admin/courses")
    ResponseEntity<?> createCourse(@Valid @RequestBody CreateCourse body, Principal principal, HttpServletRequest request) {
        var saved = courses.createCourse(body.title(), body.description(), actor(principal, request));
        return ResponseEntity.created(URI.create("/api/v1/admin/courses/" + saved.courseId())).body(response(saved, request));
    }

    /** 校验并提交课程名称或简介的更新。 */
    @PatchMapping("/admin/courses/{courseId}")
    ApiResponse<?> editCourse(@PathVariable long courseId, @Valid @RequestBody EditCourse body,
                              Principal principal, HttpServletRequest request) {
        validateTitle(body.title);
        return response(courses.editCourse(courseId, body.title, body.hasDescription, body.description,
                body.expectedRevision, actor(principal, request)), request);
    }

    /** 使用请求幂等键发布指定课程。 */
    @PostMapping("/admin/courses/{courseId}/publish")
    ApiResponse<?> publish(@PathVariable long courseId, @Valid @RequestBody Publish body,
                           @RequestHeader(name = "Idempotency-Key", required = false) String key,
                           Principal principal, HttpServletRequest request) {
        return response(courses.changeStatus(courseId, true, body.expectedRevision(), null,
                requireKey(key), actor(principal, request)), request);
    }

    /** 使用请求幂等键下架指定课程并记录可选原因。 */
    @PostMapping("/admin/courses/{courseId}/unpublish")
    ApiResponse<?> unpublish(@PathVariable long courseId, @Valid @RequestBody Unpublish body,
                             @RequestHeader(name = "Idempotency-Key", required = false) String key,
                             Principal principal, HttpServletRequest request) {
        return response(courses.changeStatus(courseId, false, body.expectedRevision(), body.reason(),
                requireKey(key), actor(principal, request)), request);
    }

    /** 在指定课程下创建章节。 */
    @PostMapping("/admin/courses/{courseId}/chapters")
    ResponseEntity<?> createChapter(@PathVariable long courseId, @Valid @RequestBody CreateChapter body,
                                    Principal principal, HttpServletRequest request) {
        var chapter = courses.createChapter(courseId, body.title(), body.sortOrder(), actor(principal, request));
        return ResponseEntity.status(HttpStatus.CREATED).body(response(chapter, request));
    }

    /** 在指定课程内更新章节名称、顺序或启用状态。 */
    @PatchMapping("/admin/courses/{courseId}/chapters/{chapterId}")
    ApiResponse<?> editChapter(@PathVariable long courseId, @PathVariable long chapterId,
                               @Valid @RequestBody EditChapter body, Principal principal, HttpServletRequest request) {
        validateTitle(body.title());
        return response(courses.editChapter(courseId, chapterId, body.title(), body.sortOrder(), body.enabled(),
                body.expectedRevision(), actor(principal, request)), request);
    }

    /** 在指定课程的指定章节下新增知识点。 */
    @PostMapping("/admin/courses/{courseId}/chapters/{chapterId}/knowledge-points")
    ResponseEntity<?> createPoint(@PathVariable long courseId, @PathVariable long chapterId,
                                  @Valid @RequestBody CreatePoint body, Principal principal, HttpServletRequest request) {
        var point = courses.createPoint(courseId, chapterId, body.title(), actor(principal, request));
        return ResponseEntity.status(HttpStatus.CREATED).body(response(point, request));
    }

    /** 更新指定目录中的知识点名称或启用状态。 */
    @PatchMapping("/admin/courses/{courseId}/chapters/{chapterId}/knowledge-points/{knowledgePointId}")
    ApiResponse<?> editPoint(@PathVariable long courseId, @PathVariable long chapterId,
                             @PathVariable long knowledgePointId, @Valid @RequestBody EditPoint body,
                             Principal principal, HttpServletRequest request) {
        validateTitle(body.title());
        return response(courses.editPoint(courseId, chapterId, knowledgePointId, body.title(), body.enabled(),
                body.expectedRevision(), actor(principal, request)), request);
    }

    /** 将课程业务异常和资源依赖明细转换成标准问题详情。 */
    @ExceptionHandler(CourseProblem.class)
    ResponseEntity<ProblemDetail> courseError(CourseProblem problem, HttpServletRequest request) {
        var result = GlobalExceptionHandler.buildProblem(problem.status,
                problem.code.toLowerCase(Locale.ROOT).replace('_', '-'), "课程操作未完成",
                problem.getMessage(), problem.code, RequestIdFilter.currentRequestId(request));
        if (problem.dependencies != null) result.getBody().setProperty("dependencies", problem.dependencies);
        return result;
    }

    /** 返回同一父目录中存在同名节点时的冲突响应。 */
    @ExceptionHandler(DuplicateKeyException.class)
    ResponseEntity<ProblemDetail> duplicate(HttpServletRequest request) {
        return courseError(CourseProblem.conflict("DUPLICATE_NAME", "当前目录下已有同名节点。"), request);
    }

    /** 返回路径标识或分页参数格式错误时的响应。 */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ResponseEntity<ProblemDetail> invalidParameter(HttpServletRequest request) {
        return courseError(new CourseProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "标识或分页参数格式有误。"), request);
    }

    /** 检查状态变更请求是否携带符合格式的幂等键。 */
    private static String requireKey(String key) {
        if (key == null || !key.matches("[A-Za-z0-9._~-]{1,128}")) {
            throw new CourseProblem(HttpStatus.BAD_REQUEST, "MISSING_IDEMPOTENCY_KEY", "请提供有效的 Idempotency-Key。");
        }
        return key;
    }

    /** 仅在提供名称时检查名称是否为空白。 */
    private static void validateTitle(String title) {
        if (title != null && title.isBlank()) throw invalid("名称不能为空。");
    }

    /** 检查分页范围与关键词长度。 */
    private static void validatePage(int page, int size, String keyword) {
        if (page < 1 || size < 1 || size > 100 || (keyword != null && keyword.length() > 128)) {
            throw invalid("请检查页码、每页条数或搜索词长度。");
        }
    }

    /** 构造课程输入未通过校验时的业务错误。 */
    private static CourseProblem invalid(String message) {
        return new CourseProblem(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", message);
    }

    /** 从登录主体和请求上下文提取审计所需信息。 */
    private static CourseCatalogService.Actor actor(Principal principal, HttpServletRequest request) {
        return new CourseCatalogService.Actor(Long.parseLong(principal.getName()), RequestIdFilter.currentRequestId(request));
    }

    /** 将课程接口结果和请求标识封装为统一响应。 */
    private static <T> ApiResponse<T> response(T data, HttpServletRequest request) {
        return ApiResponse.of(data, RequestIdFilter.currentRequestId(request));
    }
}

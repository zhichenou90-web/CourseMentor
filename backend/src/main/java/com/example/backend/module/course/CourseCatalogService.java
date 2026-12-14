package com.example.backend.module.course;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static java.util.stream.Collectors.groupingBy;

/** 实现课程查询、目录维护、状态流转与一致性校验。 */
@Service
class CourseCatalogService {

    /** 封装分页列表、页码、页大小和总条数。 */
    record Page<T>(List<T> items, int page, int pageSize, long total) {}
    /** 描述管理员可维护的知识点。 */
    record PointView(String knowledgePointId, String chapterId, String title, boolean enabled, int revision) {}
    /** 描述管理员可维护的章节及其知识点。 */
    record ChapterView(String chapterId, String courseId, String title, int sortOrder, boolean enabled,
                       int revision, List<PointView> knowledgePoints) {}
    /** 描述管理员课程列表的一项。 */
    record AdminCourse(String courseId, String courseCode, String title, String description, String status,
                       int revision, Instant updatedAt, long chapterCount) {}
    /** 描述管理员课程详情、目录和发布内容概况。 */
    record AdminDetail(String courseId, String courseCode, String title, String description, String status,
                       int revision, Instant updatedAt, List<ChapterView> chapters,
                       CourseCatalogMapper.Readiness readiness) {}
    /** 描述学生侧列表可见的已发布课程（统一以 UTC 带时区时间点返回）。 */
    record StudentCourseView(String courseId, String courseCode, String title, String description,
                             Instant updatedAt, long chapterCount) {}
    /** 表示学生可见的知识点信息。 */
    record StudentPoint(String knowledgePointId, String title) {}
    /** 表示学生可见的章节及其有效知识点。 */
    record StudentChapter(String chapterId, String title, int sortOrder, List<StudentPoint> knowledgePoints) {}
    /** 表示学生可见的已发布课程详情。 */
    record StudentDetail(String courseId, String title, String description, List<StudentChapter> chapters) {}
    /** 保存一次课程发布或下架的结果。 */
    record Transition(String courseId, String status, int revision, Instant updatedAt,
                      CourseCatalogMapper.Readiness readiness, String reason) {}
    /** 记录审计所用的已认证操作者和请求标识。 */
    record Actor(long id, String trace) {}

    private final CourseCatalogMapper db;
    private final ObjectMapper json;

    /** 接收课程持久化与操作回执序列化依赖。 */
    CourseCatalogService(CourseCatalogMapper db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    /** 分页读取符合条件的管理员课程列表。 */
    @Transactional(readOnly = true)
    public Page<AdminCourse> adminList(String status, String keyword, int page, int size) {
        var rows = db.adminCourses(status, keyword, size, (page - 1L) * size).stream()
                .map(row -> new AdminCourse(row.courseId(), row.courseCode(), row.title(), row.description(),
                        row.status(), row.revision(), row.updatedAt().toInstant(ZoneOffset.UTC), row.chapterCount())).toList();
        return new Page<>(rows, page, size, db.countCourses(status, keyword));
    }

    /** 分页读取仅含已发布课程的学生列表，并将存储时间统一转换为 UTC 带时区时间点。 */
    @Transactional(readOnly = true)
    public Page<StudentCourseView> studentList(String keyword, int page, int size) {
        var rows = db.studentCourses("PUBLISHED", keyword, size, (page - 1L) * size).stream()
                .map(row -> new StudentCourseView(row.courseId(), row.courseCode(), row.title(), row.description(),
                        row.updatedAt().toInstant(ZoneOffset.UTC), row.chapterCount()))
                .toList();
        return new Page<>(rows, page, size, db.countCourses("PUBLISHED", keyword));
    }

    /** 读取指定课程启用的章节和知识点。 */
    @Transactional(readOnly = true)
    public StudentDetail studentDetail(long id) {
        var course = db.course(id);
        if (course == null || !"PUBLISHED".equals(course.status())) {
            throw CourseProblem.missing();
        }
        var points = pointsByChapter(id);
        var chapters = db.chapters(id).stream().filter(CourseCatalogMapper.Chapter::enabled)
                .map(chapter -> new StudentChapter(Long.toString(chapter.id()), chapter.title(), chapter.sortOrder(),
                        points.getOrDefault(chapter.id(), List.of()).stream()
                                .filter(CourseCatalogMapper.Point::enabled)
                                .map(point -> new StudentPoint(Long.toString(point.id()), point.title())).toList()))
                .toList();
        return new StudentDetail(Long.toString(id), course.title(), course.description(), chapters);
    }

    /** 读取课程详情、管理员可维护目录和就绪概况。 */
    @Transactional(readOnly = true)
    public AdminDetail adminDetail(long id) {
        var course = db.course(id);
        if (course == null) throw CourseProblem.missing();
        var points = pointsByChapter(id);
        var chapters = db.chapters(id).stream()
                .map(chapter -> chapterView(chapter, points.getOrDefault(chapter.id(), List.of()))).toList();
        return new AdminDetail(Long.toString(id), course.courseCode(), course.title(), course.description(),
                course.status(), course.revision(), course.updatedAt().toInstant(ZoneOffset.UTC), chapters, db.readiness(id));
    }

    /** 生成稳定课程编码，创建草稿课程并写审计。 */
    @Transactional
    public AdminCourse createCourse(String title, String description, Actor actor) {
        String code = "course-" + UUID.randomUUID();
        db.insertCourse(code, title.strip(), description);
        var saved = db.courseByCode(code);
        audit(actor, saved.id(), "COURSE_CREATED", "COURSE", saved.id());
        return summary(saved, 0);
    }

    /** 锁定课程、核对修订号后更新基本信息。 */
    @Transactional
    public AdminCourse editCourse(long id, String title, boolean hasDescription, String description,
                                int revision, Actor actor) {
        var course = lock(id);
        checkRevision(course.revision(), revision);
        db.editCourse(id, title == null ? course.title() : title.strip(),
                hasDescription ? description : course.description());
        audit(actor, id, "COURSE_UPDATED", "COURSE", id);
        return summary(db.course(id), db.chapters(id).size());
    }

    /** 在同一事务中校验修订号、变更状态并写入幂等回执和审计。 */
    @Transactional
    public Transition changeStatus(long id, boolean publishing, int revision, String reason, String key, Actor actor) {
        var course = lock(id);
        String action = publishing ? "COURSE_PUBLISH" : "COURSE_UNPUBLISH";
        String courseId = Long.toString(id);
        String scope = "course:" + courseId;
        String normalizedReason = reason == null || reason.isBlank() ? null : reason.strip();
        String digest = digest(revision + "\n" + (normalizedReason == null ? "" : normalizedReason));
        String keyDigest = digest(key);
        var receipt = db.receipt(actor.id(), scope, action, keyDigest);
        if (receipt != null) {
            if (!digest.equals(receipt.requestDigest())) {
                throw CourseProblem.conflict("IDEMPOTENCY_CONFLICT", "同一幂等键已用于不同请求。");
            }
            return json.readValue(receipt.responseJson(), Transition.class);
        }
        checkRevision(course.revision(), revision);
        if (publishing) {
            if ("PUBLISHED".equals(course.status())) {
                throw CourseProblem.conflict("COURSE_ALREADY_PUBLISHED", "课程已经发布。");
            }
            requireOutline(id, course.title());
            db.publish(id);
        } else {
            if (!"PUBLISHED".equals(course.status())) {
                throw CourseProblem.conflict("COURSE_NOT_PUBLISHED", "只有已发布的课程可以下架。");
            }
            db.unpublish(id);
        }
        var saved = db.course(id);
        var result = new Transition(courseId, saved.status(), saved.revision(),
                saved.updatedAt().toInstant(ZoneOffset.UTC), db.readiness(id), normalizedReason);
        db.saveReceipt(actor.id(), scope, action, keyDigest, digest, courseId, json.writeValueAsString(result));
        audit(actor, id, action, "COURSE", id);
        return result;
    }

    /** 在锁定课程下创建章节并写审计。 */
    @Transactional
    public ChapterView createChapter(long id, String title, int order, Actor actor) {
        lock(id);
        db.insertChapter(id, title.strip(), order);
        var chapter = db.chapters(id).stream().filter(item -> item.title().equals(title.strip())).findFirst().orElseThrow();
        audit(actor, id, "CHAPTER_CREATED", "CHAPTER", chapter.id());
        return chapterView(chapter, List.of());
    }

    /** 核对章节归属、修订号和停用条件后保存章节。 */
    @Transactional
    public ChapterView editChapter(long id, long chapterId, String title, Integer order, Boolean enabled,
                                   int revision, Actor actor) {
        var course = lock(id);
        var chapter = findChapter(id, chapterId);
        checkRevision(chapter.revision(), revision);
        boolean active = enabled != null ? enabled : chapter.enabled();
        if (chapter.enabled() && !active) checkDependencies(id, chapterId, null);
        db.editChapter(id, chapterId, title == null ? chapter.title() : title.strip(),
                order == null ? chapter.sortOrder() : order, active ? "ACTIVE" : "DISABLED");
        if ("PUBLISHED".equals(course.status())) requireOutline(id, course.title());
        audit(actor, id, "CHAPTER_UPDATED", "CHAPTER", chapterId);
        return chapterView(findChapter(id, chapterId), pointsByChapter(id).getOrDefault(chapterId, List.of()));
    }

    /** 验证章节属于当前课程后创建知识点。 */
    @Transactional
    public PointView createPoint(long id, long chapterId, String title, Actor actor) {
        lock(id);
        findChapter(id, chapterId);
        db.insertPoint(id, chapterId, title.strip());
        var point = pointsByChapter(id).getOrDefault(chapterId, List.of()).stream()
                .filter(item -> item.title().equals(title.strip())).findFirst().orElseThrow();
        audit(actor, id, "KNOWLEDGE_POINT_CREATED", "KNOWLEDGE_POINT", point.id());
        return pointView(point);
    }

    /** 核对知识点归属、修订号及发布依赖后保存。 */
    @Transactional
    public PointView editPoint(long id, long chapterId, long pointId, String title, Boolean enabled,
                              int revision, Actor actor) {
        var course = lock(id);
        findChapter(id, chapterId);
        var point = findPoint(id, chapterId, pointId);
        checkRevision(point.revision(), revision);
        boolean active = enabled != null ? enabled : point.enabled();
        if (point.enabled() && !active) checkDependencies(id, chapterId, pointId);
        db.editPoint(id, chapterId, pointId, title == null ? point.title() : title.strip(),
                active ? "ACTIVE" : "DISABLED");
        if ("PUBLISHED".equals(course.status())) requireOutline(id, course.title());
        audit(actor, id, "KNOWLEDGE_POINT_UPDATED", "KNOWLEDGE_POINT", pointId);
        return pointView(findPoint(id, chapterId, pointId));
    }

    /** 取得当前课程写锁，课程不存在时抛出业务错误。 */
    private CourseCatalogMapper.Course lock(long id) {
        var row = db.lockCourse(id);
        if (row == null) throw CourseProblem.missing();
        return row;
    }

    /** 按章节归组课程内知识点，供目录组装使用。 */
    private Map<Long, List<CourseCatalogMapper.Point>> pointsByChapter(long id) {
        return db.points(id).stream().collect(groupingBy(CourseCatalogMapper.Point::chapterId));
    }

    /** 在指定课程中查找章节。 */
    private CourseCatalogMapper.Chapter findChapter(long id, long chapterId) {
        return db.chapters(id).stream().filter(chapter -> chapter.id() == chapterId).findFirst()
                .orElseThrow(CourseProblem::missing);
    }

    /** 在指定课程的指定章节中查找知识点。 */
    private CourseCatalogMapper.Point findPoint(long id, long chapterId, long pointId) {
        return pointsByChapter(id).getOrDefault(chapterId, List.of()).stream()
                .filter(point -> point.id() == pointId).findFirst().orElseThrow(CourseProblem::missing);
    }

    /** 在停用前检查目录节点是否仍被已发布资源引用。 */
    private void checkDependencies(long courseId, long chapterId, Long pointId) {
        var deps = db.dependencies(courseId, chapterId, pointId);
        if (deps.documents() + deps.chunks() + deps.questions() > 0) {
            throw new CourseProblem(HttpStatus.CONFLICT, "RESOURCE_IN_USE",
                    "该目录仍关联已发布内容，请先处理受影响的资料、切片或题目。", deps);
        }
    }

    /** 检查课程发布所需的有效目录和课程名称。 */
    private void requireOutline(long id, String title) {
        if (title.isBlank() || !db.hasActiveOutline(id)) {
            throw CourseProblem.conflict("COURSE_OUTLINE_REQUIRED", "课程须保留至少一个启用的章节及其启用的知识点。");
        }
    }

    /** 核对客户端发起编辑时的修订号是否仍有效。 */
    private static void checkRevision(int current, int expected) {
        if (current != expected) {
            throw CourseProblem.conflict("VERSION_CONFLICT", "内容已更新，请重新加载最新版本后再编辑。");
        }
    }

    /** 写入当前请求对应的课程操作审计。 */
    private void audit(Actor actor, long course, String action, String type, long target) {
        db.audit(actor.id(), course, action, type, Long.toString(target), actor.trace());
    }

    /** 把数据库课程行转换成管理员列表摘要。 */
    private static AdminCourse summary(CourseCatalogMapper.Course row, long chapterCount) {
        return new AdminCourse(Long.toString(row.id()), row.courseCode(), row.title(), row.description(),
                row.status(), row.revision(), row.updatedAt().toInstant(ZoneOffset.UTC), chapterCount);
    }

    /** 组装管理员章节信息及其知识点。 */
    private static ChapterView chapterView(CourseCatalogMapper.Chapter row, List<CourseCatalogMapper.Point> points) {
        return new ChapterView(Long.toString(row.id()), Long.toString(row.courseId()), row.title(), row.sortOrder(),
                row.enabled(), row.revision(), points.stream().map(CourseCatalogService::pointView).toList());
    }

    /** 把数据库知识点行转换成管理员视图。 */
    private static PointView pointView(CourseCatalogMapper.Point row) {
        return new PointView(Long.toString(row.id()), Long.toString(row.chapterId()), row.title(), row.enabled(), row.revision());
    }

    /** 计算稳定的请求摘要，用于识别同一幂等键对应的请求内容。 */
    private static String digest(String input) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("无法计算请求摘要", ex);
        }
    }
}

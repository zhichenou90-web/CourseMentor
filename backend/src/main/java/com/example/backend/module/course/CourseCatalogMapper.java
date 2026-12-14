package com.example.backend.module.course;

import org.apache.ibatis.annotations.*;
import java.time.LocalDateTime;
import java.util.List;

/** 提供课程目录、发布依赖、操作回执和审计的数据库访问。 */
@Mapper
interface CourseCatalogMapper {

    /** 映射课程表的基本信息、状态及修订号。 */
    record Course(long id, String courseCode, String title, String description, String status,
                  int revision, LocalDateTime updatedAt) {}
    /** 映射管理员课程列表所需的字段和章节计数。 */
    record CourseSummary(String courseId, String courseCode, String title, String description,
                         String status, int revision, LocalDateTime updatedAt, long chapterCount) {}
    /** 映射学生侧列表可见的课程信息。 */
    record StudentCourse(String courseId, String courseCode, String title, String description,
                         LocalDateTime updatedAt, long chapterCount) {}
    /** 映射具有课程归属、排序和启用状态的章节。 */
    record Chapter(long id, long courseId, String title, int sortOrder, boolean enabled, int revision) {}
    /** 映射具有章节归属、启用状态和修订号的知识点。 */
    record Point(long id, long chapterId, String title, boolean enabled, int revision) {}
    /** 汇总资料、切片和题目的数量。 */
    record Readiness(long documents, long chunks, long questions) {}
    /** 保存请求摘要和首次完成的发布或下架回执。 */
    record Receipt(String requestDigest, String responseJson) {}

    String COURSE_COLUMNS = "id, course_code, title, description, status, revision, updated_at";
    String FILTER = """
            WHERE (#{status} IS NULL OR c.status = #{status})
              AND (#{keyword} IS NULL
                   OR LOCATE(#{keyword}, c.title) > 0
                   OR LOCATE(#{keyword}, COALESCE(c.description, '')) > 0
                   OR LOCATE(#{keyword}, c.course_code) > 0)
            """;

    /** 统计满足状态与关键词筛选的课程数量。 */
    @Select("SELECT COUNT(*) FROM course c " + FILTER)
    long countCourses(String status, String keyword);

    /** 按更新时间分页读取管理员课程摘要。 */
    @Select("""
            SELECT CAST(c.id AS CHAR) AS course_id, c.course_code, c.title, c.description, c.status,
                   c.revision, c.updated_at,
                   (SELECT COUNT(*) FROM chapter WHERE course_id = c.id) AS chapter_count
            FROM course c
            """ + FILTER + " ORDER BY c.updated_at DESC, c.id DESC LIMIT #{size} OFFSET #{offset}")
    List<CourseSummary> adminCourses(String status, String keyword, int size, long offset);

    /** 分页读取学生可见的课程摘要。 */
    @Select("""
            SELECT CAST(c.id AS CHAR) AS course_id, c.course_code, c.title, c.description, c.updated_at,
                   (SELECT COUNT(*) FROM chapter WHERE course_id = c.id AND status = 'ACTIVE') AS chapter_count
            FROM course c
            """ + FILTER + " ORDER BY c.id DESC LIMIT #{size} OFFSET #{offset}")
    List<StudentCourse> studentCourses(String status, String keyword, int size, long offset);

    /** 按标识读取课程记录。 */
    @Select("SELECT " + COURSE_COLUMNS + " FROM course WHERE id = #{id}")
    Course course(long id);

    /** 加锁读取课程，串行处理同一课程的目录与状态变更。 */
    @Select("SELECT " + COURSE_COLUMNS + " FROM course WHERE id = #{id} FOR UPDATE")
    Course lockCourse(long id);

    /** 按稳定课程编码读取课程记录。 */
    @Select("SELECT " + COURSE_COLUMNS + " FROM course WHERE course_code = #{code}")
    Course courseByCode(String code);

    /** 新增草稿课程并用 UTC 时间初始化记录。 */
    @Insert("INSERT INTO course(course_code, title, description, created_at, updated_at) VALUES (#{code}, #{title}, #{description}, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))")
    void insertCourse(String code, String title, String description);

    /** 更新锁定课程的基本信息并递增修订号。 */
    @Update("""
            UPDATE course SET title = #{title}, description = #{description}, revision = revision + 1, updated_at = UTC_TIMESTAMP(3)
            WHERE id = #{id}
            """)
    void editCourse(long id, String title, String description);

    /** 把锁定课程改为已发布并记录发布时间。 */
    @Update("""
            UPDATE course SET status = 'PUBLISHED', published_at = UTC_TIMESTAMP(3), revision = revision + 1, updated_at = UTC_TIMESTAMP(3)
            WHERE id = #{id}
            """)
    void publish(long id);

    /** 把锁定课程改为已下架并递增修订号。 */
    @Update("UPDATE course SET status = 'UNPUBLISHED', revision = revision + 1, updated_at = UTC_TIMESTAMP(3) WHERE id = #{id}")
    void unpublish(long id);

    /** 按排序值和标识读取指定课程的章节。 */
    @Select("""
            SELECT id, course_id, title, sort_order, status = 'ACTIVE' AS enabled, revision FROM chapter
            WHERE course_id = #{courseId} ORDER BY sort_order, id
            """)
    List<Chapter> chapters(long courseId);

    /** 读取指定课程的知识点，并保持排序稳定。 */
    @Select("""
            SELECT id, chapter_id, title, status = 'ACTIVE' AS enabled, revision FROM knowledge_point
            WHERE course_id = #{courseId} ORDER BY sort_order, id
            """)
    List<Point> points(long courseId);

    /** 检查课程是否至少有一个有效章节及其有效知识点。 */
    @Select("""
            SELECT EXISTS(SELECT 1 FROM chapter c JOIN knowledge_point p
              ON p.course_id = c.course_id AND p.chapter_id = c.id
              WHERE c.course_id = #{courseId} AND c.status = 'ACTIVE' AND p.status = 'ACTIVE')
            """)
    boolean hasActiveOutline(long courseId);

    /** 在指定课程下写入新章节。 */
    @Insert("INSERT INTO chapter(course_id, title, sort_order) VALUES (#{courseId}, #{title}, #{sortOrder})")
    void insertChapter(long courseId, String title, int sortOrder);

    /** 在课程范围内更新章节并递增修订号。 */
    @Update("""
            UPDATE chapter SET title = #{title}, sort_order = #{sortOrder}, status = #{status}, revision = revision + 1
            WHERE course_id = #{courseId} AND id = #{id}
            """)
    void editChapter(long courseId, long id, String title, int sortOrder, String status);

    /** 在指定课程章节下写入新知识点。 */
    @Insert("INSERT INTO knowledge_point(course_id, chapter_id, title) VALUES (#{courseId}, #{chapterId}, #{title})")
    void insertPoint(long courseId, long chapterId, String title);

    /** 在课程和章节范围内更新知识点及其修订号。 */
    @Update("""
            UPDATE knowledge_point SET title = #{title}, status = #{status}, revision = revision + 1
            WHERE course_id = #{courseId} AND chapter_id = #{chapterId} AND id = #{id}
            """)
    void editPoint(long courseId, long chapterId, long id, String title, String status);

    String CURRENT_DOC = """
            FROM course_document d JOIN document_version v
              ON v.course_id = d.course_id AND v.document_id = d.id AND v.id = d.current_version_id
            WHERE d.course_id = #{courseId} AND d.availability_status = 'ACTIVE'
              AND v.review_status = 'APPROVED' AND v.index_status = 'READY'
            """;
    String CURRENT_CHUNK = """
            FROM knowledge_chunk k JOIN course_document d
              ON d.course_id = k.course_id AND d.current_version_id = k.document_version_id
            JOIN document_version v ON v.id = k.document_version_id
            WHERE k.course_id = #{courseId} AND d.availability_status = 'ACTIVE'
              AND v.review_status = 'APPROVED' AND v.index_status = 'READY'
              AND k.is_enabled = 1 AND k.review_status = 'APPROVED'
            """;
    String CURRENT_QUESTION = """
            FROM question q JOIN question_version v
              ON v.course_id = q.course_id AND v.question_id = q.id AND v.id = q.current_version_id
            WHERE q.course_id = #{courseId} AND q.availability_status = 'ACTIVE' AND v.review_status = 'APPROVED'
            """;

    /** 统计指定课程已就绪的资料、切片和题目。 */
    @Select("SELECT (SELECT COUNT(*) " + CURRENT_DOC + ") AS documents, "
            + "(SELECT COUNT(*) " + CURRENT_CHUNK + ") AS chunks, "
            + "(SELECT COUNT(*) " + CURRENT_QUESTION + ") AS questions")
    Readiness readiness(long courseId);

    /** 统计指定章节或知识点关联的已发布资源。 */
    @Select("SELECT (SELECT COUNT(*) " + CURRENT_DOC + " AND d.chapter_id = #{chapterId} AND #{pointId} IS NULL) AS documents, "
            + "(SELECT COUNT(*) " + CURRENT_CHUNK + " AND k.chapter_id = #{chapterId}"
            + " AND (#{pointId} IS NULL OR k.knowledge_point_id = #{pointId})) AS chunks, "
            + "(SELECT COUNT(*) " + CURRENT_QUESTION + " AND v.chapter_id = #{chapterId}"
            + " AND (#{pointId} IS NULL OR v.knowledge_point_id = #{pointId})) AS questions")
    Readiness dependencies(long courseId, long chapterId, Long pointId);

    /** 按操作者、课程、动作和幂等键读取既有回执。 */
    @Select("""
            SELECT request_digest, CAST(response_json AS CHAR) AS response_json
            FROM operation_request WHERE actor_id = #{actor} AND scope_key = #{scope}
              AND operation_type = #{action} AND request_key = #{key}
            """)
    Receipt receipt(long actor, String scope, String action, String key);

    /** 持久化首次完成操作的结果，供同一请求重试时回显。 */
    @Insert("""
            INSERT INTO operation_request(actor_id, scope_key, operation_type, request_key, request_digest,
              status, result_resource_id, response_json)
            VALUES (#{actor}, #{scope}, #{action}, #{key}, #{digest}, 'SUCCEEDED', #{id}, #{body})
            """)
    void saveReceipt(long actor, String scope, String action, String key, String digest, String id, String body);

    /** 写入课程域中已完成操作的审计记录。 */
    @Insert("""
            INSERT INTO audit_event(actor_id, course_id, action, target_type, target_id, result_status, trace_id)
            VALUES (#{actor}, #{courseId}, #{action}, #{targetType}, #{targetId}, 'SUCCEEDED', #{trace})
            """)
    void audit(long actor, long courseId, String action, String targetType, String targetId, String trace);
}

package com.example.backend.module.question;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;

/** 集中定义正式题库、带图资产、CSV 导入、在线练习、错题本与学习统计的请求和响应模型。 */
public final class QuestionData {
    /** 私有构造器，防止 DTO 命名空间类被实例化。 */
    private QuestionData() {}

    /** 通用分页响应结构。 */
    public record Page<T>(List<T> items, int page, int pageSize, long total) {}

    /** 题目图片引用视图，供题干或解析多图展示与无障碍说明使用。 */
    public record ImageRef(String assetId, String altText) {}

    /** 单选题单个选项的录入载荷。 */
    public record OptionInput(
            @NotBlank @Size(max = 16) String key,
            @NotBlank @Size(max = 2000) String text,
            String imageAssetId
    ) {}

    /** 单选题单个选项的展示视图，附带受控图片标识与简短替代文本。 */
    public record OptionView(String key, String text, String imageAssetId, String imageAltText) {}

    /** 新建或更新单选题草稿版本时的完整内容载荷。 */
    public record QuestionDraft(
            @NotBlank String chapterId,
            @NotBlank String knowledgePointId,
            String questionType,
            @NotBlank @Size(max = 8000) String stem,
            List<String> stemImageAssetIds,
            @NotEmpty @Valid List<OptionInput> options,
            @NotBlank @Size(max = 16) String correctOptionKey,
            @NotBlank @Size(max = 8000) String explanation,
            List<String> explanationImageAssetIds,
            @NotBlank String difficulty,
            @NotBlank @Size(max = 512) String sourceNote,
            @NotBlank @Size(max = 512) String licenseNote
    ) {}

    /** 基于已有版本派生新草稿版本的请求体。 */
    public record CreateVersionRequest(
            @NotBlank String baseVersionId,
            @Valid QuestionDraft draft
    ) {}

    /** 编辑草稿版本时的请求体，携带乐观锁修订号。 */
    public record UpdateVersionRequest(
            @NotNull Integer expectedRevision,
            String chapterId,
            String knowledgePointId,
            @Size(max = 8000) String stem,
            List<String> stemImageAssetIds,
            @Valid List<OptionInput> options,
            @Size(max = 16) String correctOptionKey,
            @Size(max = 8000) String explanation,
            List<String> explanationImageAssetIds,
            String difficulty,
            @Size(max = 512) String sourceNote,
            @Size(max = 512) String licenseNote
    ) {}

    /** 提交审核请求体。 */
    public record SubmitReviewRequest(@NotNull Integer expectedRevision) {}

    /** 题目审核请求体，decision 仅允许 APPROVE 或 RETURN。 */
    public record ReviewRequest(
            @NotBlank String decision,
            @Size(max = 500) String reason,
            @NotNull Integer expectedRevision
    ) {}

    /** 发布题目请求体，绑定目标版本与乐观锁修订号。 */
    public record PublishRequest(
            @NotBlank String versionId,
            @NotNull Integer expectedRevision
    ) {}

    /** 下架题目请求体。 */
    public record UnpublishRequest(
            @Size(max = 500) String reason,
            @NotNull Integer expectedRevision
    ) {}

    /** 上传题库图片成功后的资产视图。 */
    public record AssetView(String assetId, String courseId, String mimeType, String altText) {}

    /** 管理端题目版本详情视图。 */
    public record VersionView(
            String questionId,
            String versionId,
            int versionNo,
            int revision,
            String chapterId,
            String chapterTitle,
            String knowledgePointId,
            String knowledgePointTitle,
            String questionType,
            String stem,
            List<ImageRef> stemImages,
            List<OptionView> options,
            String correctOptionKey,
            String explanation,
            List<ImageRef> explanationImages,
            String difficulty,
            String sourceNote,
            String licenseNote,
            String reviewStatus,
            boolean isCurrentVersion,
            Instant updatedAt
    ) {}

    /** 管理端题目列表及详情聚合视图。 */
    public record AdminQuestionView(
            String questionId,
            String courseId,
            String originType,
            String availabilityStatus,
            String currentVersionId,
            String versionId,
            int versionNo,
            int revision,
            String chapterId,
            String chapterTitle,
            String knowledgePointId,
            String knowledgePointTitle,
            String questionType,
            String stem,
            List<ImageRef> stemImages,
            List<OptionView> options,
            String correctOptionKey,
            String explanation,
            List<ImageRef> explanationImages,
            String difficulty,
            String sourceNote,
            String licenseNote,
            String reviewStatus,
            Instant updatedAt,
            List<VersionBrief> versions
    ) {}

    /** 管理端题目版本历史简要条目。 */
    public record VersionBrief(
            String versionId,
            int versionNo,
            int revision,
            String reviewStatus,
            boolean isCurrentVersion,
            Instant updatedAt
    ) {}

    /** CSV 导入预检的单行硬错误。 */
    public record CsvRowError(int rowNo, String field, String code, String message) {}

    /** CSV 导入预检的单行疑似重复警告。 */
    public record CsvWarning(int rowNo, String code, String message) {}

    /** CSV 预检结果视图。 */
    public record CsvPreviewView(
            String previewId,
            Instant expiresAt,
            int validCount,
            int invalidCount,
            List<CsvWarning> warnings,
            List<CsvRowError> rowErrors
    ) {}

    /** 确认执行 CSV 批量入库的请求体。 */
    public record CsvConfirmRequest(
            @NotBlank String previewId,
            Boolean acceptDuplicateWarnings
    ) {}

    /** CSV 批量入库成功结果。 */
    public record CsvConfirmView(int importedCount, List<String> questionIds) {}

    /** 学生正式练习视图（提交作答前绝不包含标准答案与解析）。 */
    public record ExerciseQuestionView(
            String questionId,
            String questionVersionId,
            String chapterId,
            String chapterTitle,
            String knowledgePointId,
            String knowledgePointTitle,
            String questionType,
            String stem,
            List<ImageRef> stemImages,
            List<OptionView> options,
            String difficulty
    ) {}

    /** 学生提交正式作答的请求体。 */
    public record AnswerSubmitRequest(
            @NotBlank String questionId,
            @NotBlank String questionVersionId,
            @NotBlank @Size(max = 16) String selectedOptionKey
    ) {}

    /** 学生提交作答后的判分与解析视图。 */
    public record AnswerResultView(
            String attemptId,
            String questionId,
            String questionVersionId,
            Instant submittedAt,
            String selectedOptionKey,
            boolean isCorrect,
            String correctOptionKey,
            String explanation,
            List<ImageRef> explanationImages
    ) {}

    /** 学生收藏或取消收藏课程的结果视图。 */
    public record CourseBookmarkView(
            String courseId,
            boolean bookmarked,
            Instant bookmarkedAt
    ) {}

    /** 学生「我的学习」课程历史入口摘要，包含已下架课程、只读标记、收藏状态与有效章节数。 */
    public record LearningCourseView(
            String courseId,
            String title,
            String description,
            String status,
            boolean readOnly,
            long attemptCount,
            long wrongCount,
            Instant lastActivityAt,
            boolean bookmarked,
            long chapterCount
    ) {
        /** 兼容不传收藏标记与章节计数时的旧构造调用。 */
        public LearningCourseView(
                String courseId,
                String title,
                String description,
                String status,
                boolean readOnly,
                long attemptCount,
                long wrongCount,
                Instant lastActivityAt
        ) {
            this(courseId, title, description, status, readOnly, attemptCount, wrongCount, lastActivityAt, false, 0L);
        }
    }

    /** 学生本人历史作答记录视图，课程或题目下架时仅保留个人作答摘要。 */
    public record AnswerHistoryView(
            String attemptId,
            String questionId,
            String questionVersionId,
            String chapterId,
            String chapterTitle,
            String knowledgePointId,
            String knowledgePointTitle,
            String selectedOptionKey,
            boolean isCorrect,
            Instant submittedAt,
            boolean contentAccessible,
            String stem,
            String correctOptionKey,
            String explanation
    ) {}

    /** 学生错题本条目视图，课程和题目有效时展示原题、配图与解析并允许重练。 */
    public record WrongQuestionView(
            String questionId,
            String questionVersionId,
            String chapterId,
            String chapterTitle,
            String knowledgePointId,
            String knowledgePointTitle,
            int wrongCount,
            Instant firstWrongAt,
            Instant lastWrongAt,
            String lastSelectedOptionKey,
            boolean canPractice,
            String stem,
            List<ImageRef> stemImages,
            List<OptionView> options,
            String correctOptionKey,
            String explanation,
            List<ImageRef> explanationImages,
            String difficulty
    ) {}

    /** 单个知识点的作答统计视图。 */
    public record KnowledgePointStatView(
            String knowledgePointId,
            String chapterId,
            String chapterTitle,
            String title,
            long validAttempts,
            long correctCount,
            long wrongCount,
            Double accuracy,
            String sampleStatus
    ) {}

    /** 课程级学习统计视图，供学生端与 AI 学情分析工具复用同一口径。 */
    public record LearningStatsView(
            String courseId,
            Instant from,
            Instant to,
            long validAttempts,
            long correctCount,
            long wrongCount,
            Double accuracy,
            List<KnowledgePointStatView> knowledgePoints
    ) {}

    /** 供 FastAPI 在线错题工具读取的最小化错题摘要（不默认暴露标准答案和完整解析）。 */
    public record WrongQuestionAgentSummary(
            String questionId,
            String chapterId,
            String chapterTitle,
            String knowledgePointId,
            String knowledgePointTitle,
            int wrongCount,
            Instant lastWrongAt,
            String stemPreview,
            List<String> imageAltTexts
    ) {}

    /** 供 FastAPI 在线课程目录工具读取的章节结构。 */
    public record OutlineChapterView(
            String chapterId,
            String title,
            int sortOrder,
            List<OutlinePointView> knowledgePoints
    ) {}

    /** 供 FastAPI 在线课程目录工具读取的知识点结构。 */
    public record OutlinePointView(String knowledgePointId, String title, long publishedQuestionCount) {}
}

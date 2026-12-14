package com.example.backend.module.document;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;

/** 定义资料管理、任务派发和解析结果的接口数据。 */
final class DocumentData {
    /** 此类型仅用于组织资料模块的接口数据。 */
    private DocumentData() {}

    /** 四项资料用途分别登记，未勾选的用途保持关闭。 */
    record Scope(Boolean localDemoUse, Boolean studentPreviewAllowed, Boolean externalTextProcessingAllowed,
                 Boolean externalImageProcessingAllowed) {
        /** 将省略或空值的授权标记统一为关闭。 */
        Scope {
            localDemoUse = Boolean.TRUE.equals(localDemoUse);
            studentPreviewAllowed = Boolean.TRUE.equals(studentPreviewAllowed);
            externalTextProcessingAllowed = Boolean.TRUE.equals(externalTextProcessingAllowed);
            externalImageProcessingAllowed = Boolean.TRUE.equals(externalImageProcessingAllowed);
        }
    }

    /** 接收上传时填写的资料信息、可选知识库入库页码范围及用途授权。 */
    record Upload(@NotBlank @Size(max = 255) String title, @Positive Long chapterId,
                  @NotBlank @Size(max = 512) String sourceNote, @NotBlank @Size(max = 512) String licenseNote,
                  @Valid @NotNull Scope allowedScope, @Positive Integer ingestPageFrom, @Positive Integer ingestPageTo) {
        /** 兼容省略入库页码范围的旧构造方法。 */
        Upload(String title, Long chapterId, String sourceNote, String licenseNote, Scope allowedScope) {
            this(title, chapterId, sourceNote, licenseNote, allowedScope, null, null);
        }
    }

    /** 接收管理员更新资料展示归属章节的请求（null 表示归属整门课程，不影响既有切片归属）。 */
    record UpdateChapter(@Positive Long chapterId) {}

    /** 接收为既有资料创建新候选版本的模式、基准版本及可选变更信息。 */
    record CreateVersion(@NotBlank String mode, @Positive Long baseVersionId,
                         @Size(max = 255) String title, @Size(max = 512) String sourceNote,
                         @Size(max = 512) String licenseNote, @Valid Scope allowedScope,
                         @Positive Integer pdfPageFrom, @Positive Integer pdfPageTo,
                         @Positive Integer ingestPageFrom, @Positive Integer ingestPageTo) {}

    /** 统一承载新候选版本的异步任务结果（202）或待审核版本视图（201），供幂等回放。 */
    record VersionCreation(boolean async, UploadResult jobResult, VersionView versionView) {}

    /** 汇总候选版本启用切片的三档质检计数与含图数量。 */
    record QualitySummary(int passCount, int warningCount, int errorCount, int figureCount, int reviewCount) {}

    /** 下发给 AI 服务用于自动目录归属推荐的启用知识点。 */
    record OutlinePoint(String knowledgePointId, String title) {}

    /** 下发给 AI 服务用于自动目录归属推荐的启用章节及其知识点。 */
    record OutlineChapter(String chapterId, String title, List<OutlinePoint> knowledgePoints) {}

    /** 接收后台任务随切片回调上报的自动提取图片裁片。 */
    record AssetPayload(@NotBlank @Size(max = 64) String assetKey, String assetType, int pdfPage,
                        List<Double> bbox, @Size(max = 512) String captionText, String extractSource,
                        String mimeType, @NotBlank String imageBase64) {}

    /** 返回集合分页结果。 */
    record Page<T>(List<T> items, int page, int pageSize, long total) {}

    /** 返回当前任务状态及管理员可见的失败信息。 */
    record JobView(String jobId, String versionId, String jobType, int attemptNo, String status, Instant claimedAt,
                   Instant finishedAt, String errorCode, String errorSummary, boolean retryable) {}

    /** 表示资料的某一版本，原件和解析产物的存储键由服务端保管。 */
    record VersionView(String documentId, String versionId, int versionNo, String title, String chapterId,
                       String sourceNote, String licenseNote, Scope allowedScope, String reviewStatus,
                       String indexStatus, int revision, Integer ingestPageFrom, Integer ingestPageTo,
                       boolean autoPublishOnIndexReady, QualitySummary qualitySummary,
                       JobView job, JobView markdownJob, JobView chunkJob, JobView indexJob,
                       boolean isCurrentVersion, boolean parsedReady, boolean markdownReady,
                       String sourceFormat, String previewType, boolean previewReady, Instant updatedAt) {}

    /** 向学生返回可预览资料的必要元数据（含可选关联章节名称、原始格式与网页预览渲染类型）。 */
    record StudentEntry(String documentId, String versionId, String title, String chapterId, String chapterTitle,
                        String sourceLabel, String sourceFormat, String previewType, java.util.Map<Integer, String> printedPages) {}

    /** 返回资料所属章节、学生侧可用状态和解析候选。 */
    record Entry(String documentId, String courseId, String chapterId, String chapterTitle, String availabilityStatus,
                 String currentVersionId, VersionView candidate) {}

    /** 返回资料的详情和全部历史版本摘要。 */
    record Detail(Entry document, List<VersionView> versions) {}

    /** 保存创建任务时的返回数据，供幂等请求回放。 */
    record UploadResult(String documentId, String versionId, JobView job) {}

    /** 将重试请求绑定到管理员所查看的尝试号。 */
    record Retry(@NotNull @Positive Integer expectedAttemptNo) {}

    /** 向 FastAPI 下发任务归属、尝试号、修订号、原件格式、入库页范围、跳空页开关、文本与图片外发授权、Markdown 就绪标记、启用目录及租约到期时间。 */
    record Dispatch(String jobId, int attemptNo, String courseId, String versionId, String jobType,
                    String sourceFormat, int expectedRevision, Instant leaseExpiresAt, Integer pdfPageFrom, Integer pdfPageTo,
                    boolean skipBlankPages, Integer ingestPageFrom, Integer ingestPageTo, boolean externalTextProcessingAllowed,
                    boolean externalImageProcessingAllowed, boolean markdownReady, List<OutlineChapter> courseOutline) {}

    /** 触发阿里云 DocMind 转标准 Markdown 任务的可选页范围与跳空页控制参数。 */
    record MarkdownConvertRequest(@Positive @Max(500) Integer pdfPageFrom, @Positive @Max(500) Integer pdfPageTo,
                                        Boolean skipBlankPages, @NotNull @Positive Integer expectedRevision) {}

    /** 管理员在审校台微调或删减冗余插图后提交的标准 Markdown 更新内容。 */
    record MarkdownUpdateRequest(@NotBlank @Size(max = 8_000_000) String content,
                                       @NotNull @Positive Integer expectedRevision) {}

    /** 返回当前版本下已落盘的插图资产摘要，供标准 Markdown 审校台映射 asset:// 引用与展示缩略图。 */
    record AssetSummary(String assetId, String assetKey, String assetType, int pdfPage,
                        String captionText, String extractSource) {}

    /** 返回当前版本的标准 Markdown 审校详情及关联图片资产列表。 */
    record MarkdownView(String documentId, String versionId, int revision, boolean markdownReady, String content,
                        Integer ingestPageFrom, Integer ingestPageTo, int totalPages,
                        List<AssetSummary> assets, Instant updatedAt) {}

    /** 回报解析成功或失败及绑定的版本修订信息。 */
    record Completion(@NotBlank String versionId, @NotNull @Positive Integer expectedRevision,
                      @NotBlank String outcome, @Size(max = 64) String errorCode, DocumentIndex.Coverage indexCoverage) {}

    /** 保存 PDF 的物理页序、可用页签、正文和解析警告。 */
    record ParsedPage(int pdfPage, String printedPageLabel, String text, List<String> warnings) {}
}

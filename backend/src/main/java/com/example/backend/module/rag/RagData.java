package com.example.backend.module.rag;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;

/** 定义 RAG 检索范围、内部证据回查与管理端检索测试的接口数据结构。 */
public final class RagData {

    /** 此类仅用于组织 RAG 模块的数据契约。 */
    private RagData() {}

    /** 下发给 FastAPI 的可信执行上下文，课程与权限边界均由服务端生成。 */
    public record ExecutionContext(
            String executionId,
            String entry,
            String courseId,
            String actorRole,
            String chapterId,
            String knowledgePointId,
            Instant deadlineAt,
            List<String> allowedTools,
            String scopeRevision
    ) {}

    /** 描述当前课程已发布且索引就绪的一份有效资料版本。 */
    public record PublishedVersion(
            String documentId,
            String versionId,
            String documentTitle,
            String indexBuildId,
            boolean externalTextProcessingAllowed,
            boolean externalImageProcessingAllowed
    ) {}

    /** 返回限定两路召回的权威课程有效范围及版本指纹。 */
    public record RetrievalScope(
            String courseId,
            String scopeRevision,
            List<PublishedVersion> publishedVersions,
            String chapterId,
            String knowledgePointId
    ) {}

    /** 提供给 FastAPI 构建课程 BM25 语料的单条有效切片。 */
    public record RetrievalChunkItem(
            String chunkId,
            String documentId,
            String documentVersionId,
            String chapterId,
            String knowledgePointId,
            String title,
            String kind,
            String content,
            int pdfPageFrom,
            int pdfPageTo,
            String printedPageLabel,
            String assetId
    ) {}

    /** 游标分页返回课程有效切片语料。 */
    public record RetrievalChunksPage(
            List<RetrievalChunkItem> items,
            String nextCursor,
            String scopeRevision
    ) {}

    /** FastAPI 提交待复核的单个召回候选标识。 */
    public record CandidateRef(@NotBlank String versionId, @NotBlank String chunkId) {}

    /** FastAPI 批量回查证据状态与正文时的请求结构。 */
    public record EvidenceResolutionRequest(
            @NotBlank String scopeRevision,
            @NotNull @Size(max = 64) List<@NotNull @Valid CandidateRef> candidates
    ) {}

    /** 经 Spring Boot 实时复核通过的有效证据及其来源定位与授权标志。 */
    public record ResolvedEvidence(
            String chunkId,
            String documentId,
            String documentVersionId,
            String documentTitle,
            String chapterId,
            String knowledgePointId,
            String title,
            String kind,
            String content,
            int pdfPageFrom,
            int pdfPageTo,
            String printedPageLabel,
            String assetId,
            boolean externalTextAllowed,
            boolean externalImageAllowed,
            boolean studentPreviewAllowed,
            String sourceFormat
    ) {
        /** 兼容省略资料格式标识的旧构造方法，默认视为 PDF。 */
        public ResolvedEvidence(
                String chunkId, String documentId, String documentVersionId, String documentTitle,
                String chapterId, String knowledgePointId, String title, String kind, String content,
                int pdfPageFrom, int pdfPageTo, String printedPageLabel, String assetId,
                boolean externalTextAllowed, boolean externalImageAllowed, boolean studentPreviewAllowed
        ) {
            this(chunkId, documentId, documentVersionId, documentTitle, chapterId, knowledgePointId,
                    title, kind, content, pdfPageFrom, pdfPageTo, printedPageLabel, assetId,
                    externalTextAllowed, externalImageAllowed, studentPreviewAllowed, "PDF");
        }
    }

    /** 记录在复核阶段被拦截排除的候选及其原因。 */
    public record ExcludedCandidate(String versionId, String chunkId, String reason) {}

    /** 批量证据复核结果。 */
    public record EvidenceResolutionResponse(
            List<ResolvedEvidence> evidence,
            List<ExcludedCandidate> excluded,
            String scopeRevision
    ) {}

    /** 管理端检索测试公开请求体。 */
    public record RetrievalTestRequest(
            @NotBlank @Size(max = 500) String query,
            @Positive Long chapterId,
            @Positive Long knowledgePointId
    ) {}

    /** Spring Boot 转发给 FastAPI 的内部检索测试请求。 */
    public record RetrievalTestAiRequest(
            ExecutionContext context,
            String query,
            String chapterId,
            String knowledgePointId
    ) {}
}

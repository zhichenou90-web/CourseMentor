package com.example.backend.module.document;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import java.util.List;

/** 定义候选切片、页范围和审核操作的输入输出。 */
final class ChunkData {
    static final int MAX_BATCH_PAGES = 12;
    static final int MAX_CHUNKS_PER_BATCH = 300;
    static final int MAX_CHUNKS_FROM_MARKDOWN = 2000;
    static final int MAX_BATCH_REVIEW = 100;

    /** 仅用于组织切片接口的数据类型。 */
    private ChunkData() {}

    /** 要求按指定原始页范围或基于已生成标准 Markdown 整篇生成正文切片候选。 */
    record Generate(@Positive @Max(500) Integer pdfPageFrom, @Positive @Max(500) Integer pdfPageTo,
                    @NotNull @Positive Integer expectedRevision) {}

    /** 回传一个由 FastAPI 按版面或标准 Markdown 提取的候选切片，支持跨页区间、质检标记和目录推荐。 */
    record Generated(int pdfPage, Integer pdfPageTo, int ordinal, String title, String content, String printedPageLabel,
                     String kind, String assetKey, String qualityStatus, List<String> qualityFlags,
                     Long recommendedChapterId, Long recommendedKnowledgePointId) {}

    /** 表示可校对的候选、关联裁片、自动质检状态、来源及修订信息。 */
    record View(String chunkId, String courseId, String documentId, String versionId, String chapterId,
                String knowledgePointId, String assetId, String title, String kind, String content, int pdfPageFrom,
                int pdfPageTo, String printedPageLabel, String qualityStatus, List<String> qualityFlags,
                boolean autoClassified, String reviewStatus, String reviewNote,
                boolean enabled, int revision) {}

    /** 在版本的实际页上手工登记图示、表格或补充正文。 */
    record Create(@NotBlank @Size(max = 180) String title, @NotBlank String kind,
                  @NotBlank @Size(max = 4000) String content, @NotNull @Positive @Max(500) Integer pdfPageFrom,
                  @NotNull @Positive @Max(500) Integer pdfPageTo, @Positive Long chapterId, @Positive Long knowledgePointId) {}

    /** 编辑候选内容及归属，空的归属字段表示待归类。 */
    record Edit(@NotBlank @Size(max = 180) String title, @NotBlank @Size(max = 4000) String content,
                @Positive Long chapterId, @Positive Long knowledgePointId, @NotNull @Positive Integer expectedRevision) {}

    /** 按指定修订号审核或停用切片。 */
    record Review(String decision, @Size(max = 512) String reason, @NotNull @Positive Integer expectedRevision) {}

    /** 表示管理员对所选候选可以执行的批量动作。 */
    enum BatchDecision { APPROVE, DISABLE }

    /** 保存管理员看到的切片标识和修订号。 */
    record BatchItem(@NotNull @Positive Long chunkId, @NotNull @Positive Integer expectedRevision) {}

    /** 提交一批切片及可选的共同章节和知识点归属。 */
    record BatchReview(@NotNull BatchDecision decision,
                       @NotEmpty @Size(max = MAX_BATCH_REVIEW) List<@NotNull @Valid BatchItem> items,
                       @Positive Long chapterId, @Positive Long knowledgePointId) {}

    /** 返回批量处理结果及处理的切片标识，用于幂等回放。 */
    record BatchResult(BatchDecision decision, int updatedCount, List<String> chunkIds) {}

    /** 保存管理员和本次请求标识，供审计使用。 */
    record Actor(long id, String trace) {}
}

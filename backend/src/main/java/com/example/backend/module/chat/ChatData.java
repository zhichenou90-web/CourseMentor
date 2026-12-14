package com.example.backend.module.chat;

import com.example.backend.module.rag.RagData;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;

/** 集中定义课程会话、问答轮次、引用卡片、聊天即时练习及 FastAPI Agent 内部契约模型。 */
public final class ChatData {
    /** 私有构造器，防止 DTO 命名空间类被实例化。 */
    private ChatData() {}

    /** 通用分页结果。 */
    public record Page<T>(List<T> items, int page, int pageSize, long total) {}

    /** 新建课程会话请求体。 */
    public record CreateConversationRequest(@Size(max = 128) String title) {}

    /** 课程会话摘要视图，包含下架后的只读标识。 */
    public record ConversationView(
            String conversationId,
            String courseId,
            String title,
            Instant lastActivityAt,
            boolean readOnly,
            boolean busy
    ) {}

    /** 批量删除本人同课程会话的请求体。 */
    public record BatchDeleteRequest(@NotEmpty @Size(max = 50) List<String> conversationIds) {}

    /** 批量删除会话的响应结果。 */
    public record BatchDeleteView(int deletedCount) {}

    /** 针对同会话中既有 AI 即时练习的显式定位引用。 */
    public record PracticeRef(
            @NotBlank String messageId,
            int questionNo
    ) {}

    /** 阅读器“问 AI 第 N 页”携带的页级检索锚点，由服务端复核版本归属与发布可见性。 */
    public record PageFocus(
            @Size(max = 64) String documentId,
            @NotBlank @Size(max = 64) String versionId,
            @Min(1) @Max(500) int pdfPage
    ) {}

    /** 学生在课程会话中发送单轮提问或即时题作答/变式请求的载荷。 */
    public record TurnRequest(
            @NotBlank @Size(max = 2000) String text,
            String chapterId,
            @Valid PracticeRef practiceRef,
            @Size(max = 16) String selectedOptionKey,
            @Valid PageFocus pageFocus
    ) {
        /** 构造不带页级锚点的标准会话提问或即时题请求。 */
        public TurnRequest(String text, String chapterId, PracticeRef practiceRef, String selectedOptionKey) {
            this(text, chapterId, practiceRef, selectedOptionKey, null);
        }
    }

    /** 回答引用的单条课程资料出处、受权示意图预览能力与句级原文摘录（含可选小节标题供 Markdown 精准回跳）。 */
    public record CitationView(
            String citationId,
            String documentId,
            String documentVersionId,
            String documentTitle,
            int pdfPageFrom,
            int pdfPageTo,
            String printedPageLabel,
            String figureLabel,
            String figureAssetId,
            boolean canPreview,
            boolean canPreviewFigure,
            String sourceFormat,
            String previewType,
            String sectionTitle,
            String quoteText
    ) {
        /** 兼容不传句级摘录时的旧构造调用。 */
        public CitationView(
                String citationId,
                String documentId,
                String documentVersionId,
                String documentTitle,
                int pdfPageFrom,
                int pdfPageTo,
                String printedPageLabel,
                String figureLabel,
                String figureAssetId,
                boolean canPreview,
                boolean canPreviewFigure,
                String sourceFormat,
                String previewType,
                String sectionTitle
        ) {
            this(citationId, documentId, documentVersionId, documentTitle, pdfPageFrom, pdfPageTo,
                    printedPageLabel, figureLabel, figureAssetId, canPreview, canPreviewFigure,
                    sourceFormat, previewType, sectionTitle, null);
        }
    }

    /** AI 聊天即时练习中的单个选项。 */
    public record PracticeOptionView(String key, String text) {}

    /** 随会话保存并直接展示的 AI 即时单选题视图（不进入正式题库和正式统计）。 */
    public record PracticeQuestionView(
            int questionNo,
            String stem,
            List<PracticeOptionView> options,
            String referenceOptionKey,
            String explanation,
            String difficulty,
            List<String> citationIds
    ) {}

    /** 学情分析或错题总结对应的可核对统计依据窗口。 */
    public record DataBasis(
            Instant from,
            Instant to,
            long validAttempts,
            List<String> knowledgePointIds
    ) {}

    /** 会话消息视图，兼容普通问答、带引用回答、即时练习与数据依据展示。 */
    public record MessageView(
            String messageId,
            int seqNo,
            String speaker,
            String messageType,
            String content,
            Instant createdAt,
            List<CitationView> citations,
            List<PracticeQuestionView> practiceQuestions,
            DataBasis dataBasis,
            String outcome,
            String intent
    ) {}

    /** 历史消息分页响应（消息按 seqNo 升序返回，便于直接向上拼接）。 */
    public record MessagesPage(
            List<MessageView> items,
            Integer nextBeforeSeq,
            boolean readOnly
    ) {}

    /** 同步问答轮次响应，返回新增的学生提问、AI 回复与业务结论。 */
    public record TurnView(
            String turnId,
            MessageView userMessage,
            MessageView assistantMessage,
            String outcome,
            String intent
    ) {}

    /** 传递给 FastAPI 的单条历史消息投影。 */
    public record HistoryMessage(
            String messageId,
            int seqNo,
            String speaker,
            String content,
            List<PracticeQuestionView> practiceQuestions
    ) {}

    /** 传递给 FastAPI 的同会话滚动摘要与近期原文窗口。 */
    public record ConversationHistory(
            String summaryText,
            Integer throughSeqNo,
            List<HistoryMessage> recentMessages
    ) {}

    /** 传递给 FastAPI 的学生非隐私个性化学习偏好。 */
    public record UserPreferences(
            String learningGoal,
            String aiAnswerStyle
    ) {}

    /** 内部转发给 FastAPI Agent 的输入载荷，在公开提问外附加可信学习偏好。 */
    public record AgentTurnInput(
            String text,
            String chapterId,
            PracticeRef practiceRef,
            String selectedOptionKey,
            PageFocus pageFocus,
            UserPreferences userPreferences
    ) {}

    /** Spring Boot 向 FastAPI 发起 Agent 同步执行的内部请求载荷。 */
    public record AgentExecutionRequest(
            RagData.ExecutionContext context,
            String conversationId,
            String questionMessageId,
            AgentTurnInput input,
            ConversationHistory history
    ) {}

    /** FastAPI 回传的已引用证据定位（仅含版本、切片与证据编号）。 */
    public record AgentEvidenceRef(
            String evidenceNo,
            String documentVersionId,
            String chunkId
    ) {}

    /** FastAPI 生成的同会话滚动摘要更新候选。 */
    public record SummaryCandidate(
            Integer oldThroughSeqNo,
            int newThroughSeqNo,
            String summaryText
    ) {}

    /** FastAPI 返回的 Agent 单轮执行结果。 */
    public record AgentExecutionResult(
            String executionId,
            String intent,
            String outcome,
            String answer,
            List<AgentEvidenceRef> evidenceRefs,
            List<PracticeQuestionView> practiceQuestions,
            DataBasis dataBasis,
            SummaryCandidate summaryCandidate
    ) {}

    /** 供 FastAPI 在线工具按 messageId 回查同会话原消息及即时题结构的只读投影。 */
    public record InternalMessageView(
            String messageId,
            int seqNo,
            String speaker,
            String content,
            List<PracticeQuestionView> practiceQuestions
    ) {}
}

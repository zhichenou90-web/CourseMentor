package com.example.backend.module.chat;

import com.example.backend.common.api.ApiResponse;
import com.example.backend.common.web.MediaStreams;
import com.example.backend.common.web.RequestIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.WebAsyncUtils;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.security.Principal;

/** 提供学生端课程会话、历史消息、同步 AI 答疑轮次、删除、引用 PDF 与受权示意图预览公开接口。 */
@RestController
@RequestMapping("/api/v1")
class StudentChatController {
    private final ChatService chat;

    /** 注入课程会话与 AI 答疑编排服务。 */
    StudentChatController(ChatService chat) {
        this.chat = chat;
    }

    /** 分页读取本人在指定课程的会话列表（已下架课程返回只读会话）。 */
    @GetMapping("/me/courses/{courseId}/conversations")
    ApiResponse<ChatData.Page<ChatData.ConversationView>> listConversations(
            @PathVariable long courseId,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize,
            Principal student,
            HttpServletRequest request
    ) {
        return ApiResponse.of(
                chat.listConversations(Long.parseLong(student.getName()), courseId, page, pageSize),
                RequestIdFilter.currentRequestId(request));
    }

    /** 在已发布课程中新建会话（支持幂等键）。 */
    @PostMapping("/me/courses/{courseId}/conversations")
    ResponseEntity<ApiResponse<ChatData.ConversationView>> createConversation(
            @PathVariable long courseId,
            @Valid @RequestBody(required = false) ChatData.CreateConversationRequest body,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            Principal student,
            HttpServletRequest request
    ) {
        var view = chat.createConversation(Long.parseLong(student.getName()), courseId, body, idempotencyKey);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(ApiResponse.of(view, RequestIdFilter.currentRequestId(request)));
    }

    /** 按 seqNo 游标读取本人同课程会话历史消息及动态鉴权后的引用卡片。 */
    @GetMapping("/me/courses/{courseId}/conversations/{conversationId}/messages")
    ApiResponse<ChatData.MessagesPage> listMessages(
            @PathVariable long courseId,
            @PathVariable long conversationId,
            @RequestParam(required = false) Integer beforeSeq,
            @RequestParam(defaultValue = "20") int limit,
            Principal student,
            HttpServletRequest request
    ) {
        return ApiResponse.of(
                chat.listMessages(Long.parseLong(student.getName()), courseId, conversationId, beforeSeq, limit),
                RequestIdFilter.currentRequestId(request));
    }

    /** 发送课程提问、学情分析或聊天即时练习请求，同步返回本轮提问与 AI 回复。 */
    @PostMapping("/me/courses/{courseId}/conversations/{conversationId}/turns")
    ResponseEntity<ApiResponse<ChatData.TurnView>> sendTurn(
            @PathVariable long courseId,
            @PathVariable long conversationId,
            @Valid @RequestBody ChatData.TurnRequest body,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            Principal student,
            HttpServletRequest request
    ) {
        String traceId = RequestIdFilter.currentRequestId(request);
        var view = chat.executeTurn(Long.parseLong(student.getName()), courseId, conversationId, body, idempotencyKey, traceId);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(view, traceId));
    }

    /** 发送课程问答流式请求，前置校验通过后在专用异步线程池以 SSE（text/event-stream）实时推送状态、增量与最终消息。 */
    @PostMapping(
            value = "/me/courses/{courseId}/conversations/{conversationId}/turns/stream",
            produces = MediaType.TEXT_EVENT_STREAM_VALUE
    )
    ResponseEntity<StreamingResponseBody> sendTurnStream(
            @PathVariable long courseId,
            @PathVariable long conversationId,
            @Valid @RequestBody ChatData.TurnRequest body,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            Principal student,
            HttpServletRequest request
    ) {
        ChatService.PreparedStream prepared = chat.prepareTurnStream(
                Long.parseLong(student.getName()),
                courseId,
                conversationId,
                body,
                idempotencyKey,
                RequestIdFilter.currentRequestId(request)
        );
        WebAsyncUtils.getAsyncManager(request)
                .registerCallableInterceptor(prepared.interceptorKey(), prepared.lifecycleInterceptor());
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "no-cache, no-transform")
                .header("X-Accel-Buffering", "no")
                .contentType(MediaType.parseMediaType("text/event-stream;charset=UTF-8"))
                .body(prepared.body());
    }

    /** 单选删除本人会话及其消息、引用与摘要。 */
    @DeleteMapping("/me/courses/{courseId}/conversations/{conversationId}")
    ResponseEntity<Void> deleteConversation(
            @PathVariable long courseId,
            @PathVariable long conversationId,
            Principal student,
            HttpServletRequest request
    ) {
        chat.deleteConversation(Long.parseLong(student.getName()), courseId, conversationId, RequestIdFilter.currentRequestId(request));
        return ResponseEntity.noContent().build();
    }

    /** 批量删除本人同课程多个会话（先整批校验归属，再清理，支持幂等键）。 */
    @PostMapping("/me/courses/{courseId}/conversation-deletions")
    ApiResponse<ChatData.BatchDeleteView> batchDelete(
            @PathVariable long courseId,
            @Valid @RequestBody ChatData.BatchDeleteRequest body,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            Principal student,
            HttpServletRequest request
    ) {
        String traceId = RequestIdFilter.currentRequestId(request);
        return ApiResponse.of(
                chat.batchDeleteConversations(Long.parseLong(student.getName()), courseId, body, idempotencyKey, traceId),
                traceId);
    }

    /** 按当前课程、资料版本与学生预览授权返回引用资料流，支持 HTTP Range 分片快速定位页码。 */
    @GetMapping("/me/courses/{courseId}/conversations/{conversationId}/citations/{citationId}/preview")
    void previewCitation(
            @PathVariable long courseId,
            @PathVariable long conversationId,
            @PathVariable long citationId,
            @RequestHeader HttpHeaders headers,
            HttpServletResponse response,
            Principal student
    ) throws IOException {
        var file = chat.previewCitationPdf(Long.parseLong(student.getName()), courseId, conversationId, citationId);
        MediaStreams.write(file.resource(), file.mediaType(), "citation", headers, response);
    }
}

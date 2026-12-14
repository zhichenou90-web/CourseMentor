package com.example.backend.module.document;

import com.example.backend.common.api.ApiResponse;
import com.example.backend.common.web.RequestIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.security.Principal;
import java.util.Set;

/** 提供管理员按资料版本生成、查看和校对候选切片的接口。 */
@RestController
@RequestMapping("/api/v1/admin/courses/{courseId}")
class ChunkController {
    private static final String VERSION = "/documents/{documentId}/versions/{versionId}";
    private static final String CHUNK = "/knowledge-chunks/{chunkId}";
    private final ChunkService chunks;

    /** 接收受课程范围约束的切片服务。 */
    ChunkController(ChunkService chunks) {
        this.chunks = chunks;
    }

    /** 按课程跨资料分页查询切片，支持章节、知识点、资料、版本、状态、质检等级、仅当前发布版本和关键字筛选。 */
    @GetMapping("/knowledge-chunks")
    ApiResponse<?> listByCourse(@PathVariable long courseId,
                                @RequestParam(required = false) Long chapterId,
                                @RequestParam(required = false) Long knowledgePointId,
                                @RequestParam(required = false) Long documentId,
                                @RequestParam(required = false) Long versionId,
                                @RequestParam(required = false) String status,
                                @RequestParam(required = false) String qualityStatus,
                                @RequestParam(required = false) String keyword,
                                @RequestParam(defaultValue = "false") boolean publishedOnly,
                                @RequestParam(defaultValue = "1") int page,
                                @RequestParam(defaultValue = "20") int pageSize,
                                HttpServletRequest request) {
        if (page < 1 || pageSize < 1 || pageSize > 100 || keyword != null && keyword.length() > 128
                || status != null && !Set.of("PENDING_REVIEW", "APPROVED", "RETURNED", "DISABLED").contains(status)
                || qualityStatus != null && !Set.of("PASS", "WARNING", "ERROR", "REVIEW", "FIGURE", "BLOCKING").contains(qualityStatus)) {
            throw new DocumentError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_FILTER", "请检查切片筛选条件。");
        }
        return DocumentController.response(
                chunks.listByCourse(courseId, chapterId, knowledgePointId, documentId, versionId, status, qualityStatus, keyword, publishedOnly, page, pageSize),
                request);
    }

    /** 按资料版本查询候选切片、审核状态和自动质检等级。 */
    @GetMapping(VERSION + "/knowledge-chunks")
    ApiResponse<?> list(@PathVariable long courseId, @PathVariable long documentId, @PathVariable long versionId,
                        @RequestParam(required = false) String status,
                        @RequestParam(required = false) String qualityStatus,
                        @RequestParam(required = false) String keyword,
                        @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int pageSize,
                        HttpServletRequest request) {
        if (page < 1 || pageSize < 1 || pageSize > 100 || keyword != null && keyword.length() > 128
                || status != null && !Set.of("PENDING_REVIEW", "APPROVED", "RETURNED", "DISABLED").contains(status)
                || qualityStatus != null && !Set.of("PASS", "WARNING", "ERROR", "REVIEW", "FIGURE", "BLOCKING").contains(qualityStatus)) {
            throw new DocumentError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_FILTER", "请检查切片筛选条件。");
        }
        return DocumentController.response(
                chunks.list(courseId, documentId, versionId, status, qualityStatus, keyword, page, pageSize), request);
    }

    /** 提交指定页范围的异步切片任务。 */
    @PostMapping(VERSION + "/chunk-jobs")
    ResponseEntity<?> queue(@PathVariable long courseId, @PathVariable long documentId, @PathVariable long versionId,
                            @Valid @RequestBody ChunkData.Generate body,
                            @RequestHeader(name = "Idempotency-Key", required = false) String key,
                            Principal principal, HttpServletRequest request) throws IOException {
        var result = chunks.queue(courseId, documentId, versionId, body, DocumentController.operationKey(key),
                actor(principal, request));
        return ResponseEntity.accepted().body(DocumentController.response(result, request));
    }

    /** 在实际原页上手工创建图示、表格或正文说明。 */
    @PostMapping(VERSION + "/knowledge-chunks")
    ResponseEntity<?> create(@PathVariable long courseId, @PathVariable long documentId, @PathVariable long versionId,
                             @Valid @RequestBody ChunkData.Create body, Principal principal,
                             HttpServletRequest request) throws IOException {
        var result = chunks.create(courseId, documentId, versionId, body, actor(principal, request));
        return ResponseEntity.status(HttpStatus.CREATED).body(DocumentController.response(result, request));
    }

    /** 查看当前课程内指定切片的完整内容。 */
    @GetMapping(CHUNK)
    ApiResponse<?> detail(@PathVariable long courseId, @PathVariable long chunkId, HttpServletRequest request) {
        return DocumentController.response(chunks.detail(courseId, chunkId), request);
    }

    /** 按切片修订号保存正文及归属知识点。 */
    @PatchMapping(CHUNK)
    ApiResponse<?> edit(@PathVariable long courseId, @PathVariable long chunkId, @Valid @RequestBody ChunkData.Edit body,
                        Principal principal, HttpServletRequest request) {
        return DocumentController.response(chunks.edit(courseId, chunkId, body, actor(principal, request)), request);
    }

    /** 审核通过或填写原因退回选定切片。 */
    @PostMapping(CHUNK + "/review")
    ApiResponse<?> review(@PathVariable long courseId, @PathVariable long chunkId, @Valid @RequestBody ChunkData.Review body,
                          @RequestHeader(name = "Idempotency-Key", required = false) String key,
                          Principal principal, HttpServletRequest request) {
        return DocumentController.response(chunks.review(courseId, chunkId, body, false,
                DocumentController.operationKey(key), actor(principal, request)), request);
    }

    /** 停用一条候选并保留其来源及审核记录。 */
    @PostMapping(CHUNK + "/disable")
    ApiResponse<?> disable(@PathVariable long courseId, @PathVariable long chunkId, @Valid @RequestBody ChunkData.Review body,
                           @RequestHeader(name = "Idempotency-Key", required = false) String key,
                           Principal principal, HttpServletRequest request) {
        return DocumentController.response(chunks.review(courseId, chunkId, body, true,
                DocumentController.operationKey(key), actor(principal, request)), request);
    }

    /** 在同一候选版本内批量归类并通过，或批量停用已选切片。 */
    @PostMapping(VERSION + "/knowledge-chunks/batch-review")
    ApiResponse<?> batchReview(@PathVariable long courseId, @PathVariable long documentId, @PathVariable long versionId,
                               @Valid @RequestBody ChunkData.BatchReview body,
                               @RequestHeader(name = "Idempotency-Key", required = false) String key,
                               Principal principal, HttpServletRequest request) {
        return DocumentController.response(chunks.batchReview(courseId, documentId, versionId, body,
                DocumentController.operationKey(key), actor(principal, request)), request);
    }

    /** 从已认证会话提取操作人和审计追踪标识。 */
    private static ChunkData.Actor actor(Principal principal, HttpServletRequest request) {
        return new ChunkData.Actor(Long.parseLong(principal.getName()), RequestIdFilter.currentRequestId(request));
    }
}

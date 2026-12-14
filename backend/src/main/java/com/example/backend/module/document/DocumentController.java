package com.example.backend.module.document;

import com.example.backend.common.api.ApiResponse;
import com.example.backend.common.web.MediaStreams;
import com.example.backend.common.web.RequestIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.security.Principal;
import java.util.Set;

/** 提供管理员按课程维护资料及查看解析任务的接口。 */
@RestController
@RequestMapping("/api/v1/admin/courses/{courseId}")
class DocumentController {
    private final DocumentService documents;
    private final DocumentIndex index;

    /** 注入受课程范围约束的资料服务。 */
    DocumentController(DocumentService documents, DocumentIndex index) {
        this.documents = documents;
        this.index = index;
    }

    /** 显示当前课程下符合章节、关键词和状态条件的资料。 */
    @GetMapping("/documents")
    ApiResponse<?> list(@PathVariable long courseId, @RequestParam(required = false) Long chapterId,
                        @RequestParam(required = false) String keyword,
                        @RequestParam(required = false) String availabilityStatus,
                        @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int pageSize,
                        HttpServletRequest request) {
        checkPage(page, pageSize);
        if (keyword != null && keyword.length() > 128 || availabilityStatus != null
                && !Set.of("UNPUBLISHED", "PUBLISHED", "DISABLED").contains(availabilityStatus)) {
            throw new DocumentError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_FILTER", "请检查资料名称或可用状态筛选。");
        }
        return response(documents.list(courseId, chapterId, keyword, availabilityStatus, page, pageSize), request);
    }

    /** 上传原件及元数据，并用幂等键创建后台解析任务。 */
    @PostMapping(value = "/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ResponseEntity<?> upload(@PathVariable long courseId, @RequestPart("file") MultipartFile file,
                             @Valid @RequestPart("metadata") DocumentData.Upload metadata,
                             @RequestHeader(name = "Idempotency-Key", required = false) String key,
                             Principal admin, HttpServletRequest request) throws IOException {
        var result = documents.upload(courseId, Long.parseLong(admin.getName()), RequestIdFilter.currentRequestId(request),
                operationKey(key), metadata, file);
        return ResponseEntity.accepted().body(response(result, request));
    }

    /** 为既有资料创建新候选版本（换原件、重解析、重切分或重建索引），期间保留原正式版本继续服务。 */
    @PostMapping(value = "/documents/{documentId}/versions", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ResponseEntity<?> createVersion(@PathVariable long courseId, @PathVariable long documentId,
                                    @RequestPart(name = "file", required = false) MultipartFile file,
                                    @Valid @RequestPart("metadata") DocumentData.CreateVersion metadata,
                                    @RequestHeader(name = "Idempotency-Key", required = false) String key,
                                    Principal admin, HttpServletRequest request) throws IOException {
        var created = documents.createVersion(courseId, documentId, Long.parseLong(admin.getName()),
                RequestIdFilter.currentRequestId(request), operationKey(key), metadata, file);
        if (created.async()) {
            return ResponseEntity.accepted().body(response(created.jobResult(), request));
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(response(created.versionView(), request));
    }

    /** 返回资料的最新候选和版本历史。 */
    @GetMapping("/documents/{documentId}")
    ApiResponse<?> detail(@PathVariable long courseId, @PathVariable long documentId, HttpServletRequest request) {
        return response(documents.detail(courseId, documentId), request);
    }

    /** 更新资料在课程目录中的展示归属章节（null 表示整门课程），不自动改写切片归属。 */
    @PatchMapping("/documents/{documentId}")
    ApiResponse<?> updateChapter(@PathVariable long courseId, @PathVariable long documentId,
                                 @Valid @RequestBody(required = false) DocumentData.UpdateChapter body,
                                 Principal admin, HttpServletRequest request) {
        var act = actor(admin, request);
        return response(documents.updateChapter(courseId, documentId, act.id(), act.trace(), body), request);
    }

    /** 返回指定资料版本的元数据、授权和解析状态。 */
    @GetMapping("/documents/{documentId}/versions/{versionId}")
    ApiResponse<?> version(@PathVariable long courseId, @PathVariable long documentId, @PathVariable long versionId,
                           HttpServletRequest request) {
        return response(documents.version(courseId, documentId, versionId), request);
    }

    /** 审核拟发布的资料版本，核对已审核切片和目录归属。 */
    @PostMapping("/documents/{documentId}/versions/{versionId}/review")
    ApiResponse<?> review(@PathVariable long courseId, @PathVariable long documentId, @PathVariable long versionId,
                          @Valid @RequestBody DocumentIndex.Review body,
                          @RequestHeader(name = "Idempotency-Key", required = false) String key,
                          Principal admin, HttpServletRequest request) {
        return response(index.review(courseId, documentId, versionId, body, actor(admin, request), operationKey(key)), request);
    }

    /** 提交审核通过的候选版本到索引任务队列，可选在两路就绪后自动发布。 */
    @PostMapping("/documents/{documentId}/versions/{versionId}/index-jobs")
    ResponseEntity<?> index(@PathVariable long courseId, @PathVariable long documentId, @PathVariable long versionId,
                            @Valid @RequestBody DocumentIndex.Enqueue body,
                            @RequestHeader(name = "Idempotency-Key", required = false) String key,
                            Principal admin, HttpServletRequest request) {
        return ResponseEntity.accepted().body(response(
                index.enqueue(courseId, documentId, versionId, body, actor(admin, request), operationKey(key)), request));
    }

    /** 极简审核快捷入口：一键批准启用切片、通过版本审核并派发索引就绪自动发布任务。 */
    @PostMapping("/documents/{documentId}/versions/{versionId}/approve-and-publish")
    ResponseEntity<?> approveAndPublish(@PathVariable long courseId, @PathVariable long documentId, @PathVariable long versionId,
                                        @Valid @RequestBody DocumentIndex.ApproveAndPublish body,
                                        @RequestHeader(name = "Idempotency-Key", required = false) String key,
                                        Principal admin, HttpServletRequest request) {
        return ResponseEntity.accepted().body(response(
                index.approveAndPublish(courseId, documentId, versionId, body, actor(admin, request), operationKey(key)), request));
    }

    /** 明确确认后将两路索引都已成功的版本设为正式版本。 */
    @PostMapping("/documents/{documentId}/versions/{versionId}/publish")
    ApiResponse<?> publish(@PathVariable long courseId, @PathVariable long documentId, @PathVariable long versionId,
                           @Valid @RequestBody DocumentIndex.Revision body,
                           @RequestHeader(name = "Idempotency-Key", required = false) String key,
                           Principal admin, HttpServletRequest request) {
        return response(index.publish(courseId, documentId, versionId, body, actor(admin, request), operationKey(key)), request);
    }

    /** 从学生预览和后续检索范围撤销当前资料版本，支持记录可选下架原因。 */
    @PostMapping("/documents/{documentId}/unpublish")
    ApiResponse<?> unpublish(@PathVariable long courseId, @PathVariable long documentId,
                             @Valid @RequestBody DocumentIndex.Unpublish body,
                             @RequestHeader(name = "Idempotency-Key", required = false) String key,
                             Principal admin, HttpServletRequest request) {
        return response(index.unpublish(courseId, documentId, body, actor(admin, request), operationKey(key)), request);
    }

    /** 取出由登录会话与请求过滤器确定的管理员和追踪标识。 */
    private static ChunkData.Actor actor(Principal admin, HttpServletRequest request) {
        return new ChunkData.Actor(Long.parseLong(admin.getName()), RequestIdFilter.currentRequestId(request));
    }

    /** 通过受保护响应向管理员提供指定版本的图示裁片预览，用于左右对照审核。 */
    @GetMapping("/documents/{documentId}/versions/{versionId}/assets/{assetId}")
    ResponseEntity<Resource> asset(@PathVariable long courseId, @PathVariable long documentId,
                                   @PathVariable long versionId, @PathVariable long assetId) {
        return image(documents.adminAsset(courseId, documentId, versionId, assetId));
    }

    /** 通过受保护的响应向管理员提供原始上传文件，支持 HTTP Range 分片读取。 */
    @GetMapping("/documents/{documentId}/versions/{versionId}/original")
    void original(@PathVariable long courseId, @PathVariable long documentId, @PathVariable long versionId,
                  @RequestHeader HttpHeaders headers, HttpServletResponse response) throws IOException {
        var file = documents.original(courseId, documentId, versionId);
        MediaStreams.write(file.resource(), file.mediaType(), file.filename(), headers, response);
    }

    /** 向管理员提供网页内可渲染的预览流（Office 文档返回转码 PDF，其余返回原件），支持 HTTP Range 分片读取。 */
    @GetMapping("/documents/{documentId}/versions/{versionId}/preview")
    void preview(@PathVariable long courseId, @PathVariable long documentId, @PathVariable long versionId,
                 @RequestHeader HttpHeaders headers, HttpServletResponse response) throws IOException {
        var file = documents.adminPreview(courseId, documentId, versionId);
        MediaStreams.write(file.resource(), file.mediaType(), file.filename(), headers, response);
    }

    /** 提交将当前版本目标有效页转为标准化图文 Markdown 的后台任务（CONVERT_MD）。 */
    @PostMapping("/documents/{documentId}/versions/{versionId}/markdown-jobs")
    ResponseEntity<?> queueMarkdown(@PathVariable long courseId, @PathVariable long documentId, @PathVariable long versionId,
                                    @Valid @RequestBody DocumentData.MarkdownConvertRequest body,
                                    @RequestHeader(name = "Idempotency-Key", required = false) String key,
                                    Principal admin, HttpServletRequest request) throws IOException {
        var act = actor(admin, request);
        return ResponseEntity.accepted().body(response(
                documents.queueMarkdownConvert(courseId, documentId, versionId, body, operationKey(key), act.id(), act.trace()),
                request));
    }

    /** 读取指定版本的标准 Markdown 审校详情与关联图片资产列表。 */
    @GetMapping("/documents/{documentId}/versions/{versionId}/markdown")
    ApiResponse<?> markdown(@PathVariable long courseId, @PathVariable long documentId, @PathVariable long versionId,
                            HttpServletRequest request) throws IOException {
        return response(documents.getMarkdown(courseId, documentId, versionId), request);
    }

    /** 保存管理员微调或删减冗余插图后的标准 Markdown 文稿。 */
    @PutMapping("/documents/{documentId}/versions/{versionId}/markdown")
    ApiResponse<?> updateMarkdown(@PathVariable long courseId, @PathVariable long documentId, @PathVariable long versionId,
                                  @Valid @RequestBody DocumentData.MarkdownUpdateRequest body,
                                  Principal admin, HttpServletRequest request) throws IOException {
        var act = actor(admin, request);
        return response(documents.saveMarkdown(courseId, documentId, versionId, body, act.id(), act.trace()), request);
    }

    /** 按 PDF 物理页号或分页参数返回解析正文。 */
    @GetMapping("/documents/{documentId}/versions/{versionId}/parsed-pages")
    ApiResponse<?> pages(@PathVariable long courseId, @PathVariable long documentId, @PathVariable long versionId,
                         @RequestParam(required = false) Integer pdfPage, @RequestParam(defaultValue = "1") int page,
                         @RequestParam(defaultValue = "20") int pageSize, HttpServletRequest request) throws IOException {
        checkPage(page, pageSize);
        var pages = documents.parsedPages(courseId, documentId, versionId);
        if (pdfPage != null) {
            if (pdfPage < 1 || pdfPage > pages.size()) throw DocumentError.missing();
            return response(pages.get(pdfPage - 1), request);
        }
        int from = (int) Math.min((page - 1L) * pageSize, pages.size());
        var result = new DocumentData.Page<>(pages.subList(from, Math.min(from + pageSize, pages.size())),
                page, pageSize, pages.size());
        return response(result, request);
    }

    /** 查询指定课程中的后台解析任务。 */
    @GetMapping("/document-jobs/{jobId}")
    ApiResponse<?> job(@PathVariable long courseId, @PathVariable long jobId, HttpServletRequest request) {
        return response(documents.job(courseId, jobId), request);
    }

    /** 对可恢复的失败任务创建新尝试，使用幂等键避免重复派发。 */
    @PostMapping("/document-jobs/{jobId}/retry")
    ResponseEntity<?> retry(@PathVariable long courseId, @PathVariable long jobId,
                            @Valid @RequestBody DocumentData.Retry input,
                            @RequestHeader(name = "Idempotency-Key", required = false) String key,
                            Principal admin, HttpServletRequest request) {
        return ResponseEntity.accepted().body(response(documents.retry(courseId, jobId, input.expectedAttemptNo(),
                Long.parseLong(admin.getName()), RequestIdFilter.currentRequestId(request), operationKey(key)), request));
    }

    /** 统一声明受权图片资产的响应类型和安全响应头。 */
    static ResponseEntity<Resource> image(DocumentService.AssetResource asset) {
        return ResponseEntity.ok().contentType(asset.mediaType()).cacheControl(CacheControl.noStore())
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline")
                .header("X-Content-Type-Options", "nosniff")
                .header("Content-Security-Policy", "default-src 'none'").body(asset.resource());
    }

    /** 统一声明 PDF 内容类型和预览时的浏览器缓存边界。 */
    static ResponseEntity<Resource> pdf(Resource resource) {
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_PDF).cacheControl(CacheControl.noStore())
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=document.pdf")
                .header("X-Content-Type-Options", "nosniff")
                .header("Content-Security-Policy", "default-src 'none'").body(resource);
    }

    /** 检查资料写请求使用的幂等键。 */
    static String operationKey(String key) {
        if (key == null || !key.matches("[A-Za-z0-9._~-]{1,128}")) {
            throw new DocumentError(HttpStatus.BAD_REQUEST, "MISSING_IDEMPOTENCY_KEY", "请提供有效的 Idempotency-Key。");
        }
        return key;
    }

    /** 限定列表或解析页的分页范围。 */
    static void checkPage(int page, int pageSize) {
        if (page < 1 || pageSize < 1 || pageSize > 100) {
            throw new DocumentError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_FILTER", "请检查分页参数。");
        }
    }

    /** 以 API 约定的结构返回资料响应及请求标识。 */
    static <T> ApiResponse<T> response(T value, HttpServletRequest request) {
        return ApiResponse.of(value, RequestIdFilter.currentRequestId(request));
    }
}

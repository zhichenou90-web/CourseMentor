package com.example.backend.module.question;

import com.example.backend.common.api.ApiResponse;
import com.example.backend.common.web.RequestIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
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
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.security.Principal;

/** 提供管理端正式题库（含静态配图）录入、多版本修订、审核流、发布下架及 CSV 批量导入接口。 */
@RestController
@RequestMapping("/api/v1/admin/courses/{courseId}")
class AdminQuestionController {
    private final QuestionAdminService service;
    private final QuestionAssetService assets;

    /** 注入题库管理服务与题库静态图片资产服务。 */
    AdminQuestionController(QuestionAdminService service, QuestionAssetService assets) {
        this.service = service;
        this.assets = assets;
    }

    /** 按课程及可选章节、知识点、难度、状态和关键词分页查询题库。 */
    @GetMapping("/questions")
    ApiResponse<QuestionData.Page<QuestionData.AdminQuestionView>> list(
            @PathVariable long courseId,
            @RequestParam(required = false) Long chapterId,
            @RequestParam(required = false) Long knowledgePointId,
            @RequestParam(required = false) String difficulty,
            @RequestParam(required = false) String reviewStatus,
            @RequestParam(required = false) String availabilityStatus,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize,
            HttpServletRequest request
    ) {
        return ApiResponse.of(
                service.list(courseId, chapterId, knowledgePointId, difficulty, reviewStatus, availabilityStatus, keyword, page, pageSize),
                RequestIdFilter.currentRequestId(request));
    }

    /** 上传单张题库配图（支持文件选择或剪贴板截图粘贴），保存至受控本地目录且不进入向量库。 */
    @PostMapping("/question-assets")
    ResponseEntity<ApiResponse<QuestionData.AssetView>> uploadAsset(
            @PathVariable long courseId,
            @RequestPart("file") MultipartFile file,
            @RequestParam(required = false) String altText,
            HttpServletRequest request
    ) {
        QuestionData.AssetView view = assets.upload(courseId, file, altText);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(ApiResponse.of(view, RequestIdFilter.currentRequestId(request)));
    }

    /** 读取本课程下的题库图片原图，供管理端录入与审核预览。 */
    @GetMapping("/question-assets/{assetId}")
    ResponseEntity<Resource> getAsset(@PathVariable long courseId, @PathVariable long assetId) {
        var res = assets.loadForAdmin(courseId, assetId);
        return ResponseEntity.ok()
                .contentType(res.mediaType())
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline")
                .header("X-Content-Type-Options", "nosniff")
                .header("Content-Security-Policy", "default-src 'none'")
                .body(res.resource());
    }

    /** 新建正式单选题并生成第 1 版草稿。 */
    @PostMapping("/questions")
    ResponseEntity<ApiResponse<QuestionData.AdminQuestionView>> create(
            @PathVariable long courseId,
            @Valid @RequestBody QuestionData.QuestionDraft body,
            Principal admin,
            HttpServletRequest request
    ) {
        String traceId = RequestIdFilter.currentRequestId(request);
        var view = service.create(Long.parseLong(admin.getName()), courseId, body, traceId);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(view, traceId));
    }

    /** 读取单道题目详情及全部版本摘要。 */
    @GetMapping("/questions/{questionId}")
    ApiResponse<QuestionData.AdminQuestionView> detail(
            @PathVariable long courseId,
            @PathVariable long questionId,
            HttpServletRequest request
    ) {
        return ApiResponse.of(service.detail(courseId, questionId), RequestIdFilter.currentRequestId(request));
    }

    /** 读取题目指定版本的完整内容与修订号。 */
    @GetMapping("/questions/{questionId}/versions/{versionId}")
    ApiResponse<QuestionData.VersionView> versionDetail(
            @PathVariable long courseId,
            @PathVariable long questionId,
            @PathVariable long versionId,
            HttpServletRequest request
    ) {
        return ApiResponse.of(service.versionDetail(courseId, questionId, versionId), RequestIdFilter.currentRequestId(request));
    }

    /** 基于既有版本创建新的草稿版本，不影响当前已发布版本。 */
    @PostMapping("/questions/{questionId}/versions")
    ResponseEntity<ApiResponse<QuestionData.VersionView>> createVersion(
            @PathVariable long courseId,
            @PathVariable long questionId,
            @Valid @RequestBody QuestionData.CreateVersionRequest body,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            Principal admin,
            HttpServletRequest request
    ) {
        String traceId = RequestIdFilter.currentRequestId(request);
        var view = service.createVersion(Long.parseLong(admin.getName()), courseId, questionId, body, idempotencyKey, traceId);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(view, traceId));
    }

    /** 编辑未发布的草稿版本内容。 */
    @PatchMapping("/questions/{questionId}/versions/{versionId}")
    ApiResponse<QuestionData.VersionView> updateVersion(
            @PathVariable long courseId,
            @PathVariable long questionId,
            @PathVariable long versionId,
            @Valid @RequestBody QuestionData.UpdateVersionRequest body,
            Principal admin,
            HttpServletRequest request
    ) {
        String traceId = RequestIdFilter.currentRequestId(request);
        return ApiResponse.of(
                service.updateVersion(Long.parseLong(admin.getName()), courseId, questionId, versionId, body, traceId),
                traceId);
    }

    /** 将草稿版本提交审核。 */
    @PostMapping("/questions/{questionId}/versions/{versionId}/submit-review")
    ApiResponse<QuestionData.VersionView> submitReview(
            @PathVariable long courseId,
            @PathVariable long questionId,
            @PathVariable long versionId,
            @Valid @RequestBody QuestionData.SubmitReviewRequest body,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            Principal admin,
            HttpServletRequest request
    ) {
        String traceId = RequestIdFilter.currentRequestId(request);
        return ApiResponse.of(
                service.submitReview(Long.parseLong(admin.getName()), courseId, questionId, versionId, body, idempotencyKey, traceId),
                traceId);
    }

    /** 审核通过或退回题目版本。 */
    @PostMapping("/questions/{questionId}/versions/{versionId}/review")
    ApiResponse<QuestionData.VersionView> review(
            @PathVariable long courseId,
            @PathVariable long questionId,
            @PathVariable long versionId,
            @Valid @RequestBody QuestionData.ReviewRequest body,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            Principal admin,
            HttpServletRequest request
    ) {
        String traceId = RequestIdFilter.currentRequestId(request);
        return ApiResponse.of(
                service.review(Long.parseLong(admin.getName()), courseId, questionId, versionId, body, idempotencyKey, traceId),
                traceId);
    }

    /** 将审核通过的版本发布为当前正式练习版本。 */
    @PostMapping("/questions/{questionId}/publish")
    ApiResponse<QuestionData.AdminQuestionView> publish(
            @PathVariable long courseId,
            @PathVariable long questionId,
            @Valid @RequestBody QuestionData.PublishRequest body,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            Principal admin,
            HttpServletRequest request
    ) {
        String traceId = RequestIdFilter.currentRequestId(request);
        return ApiResponse.of(
                service.publish(Long.parseLong(admin.getName()), courseId, questionId, body, idempotencyKey, traceId),
                traceId);
    }

    /** 下架正式题目并退出新练习范围。 */
    @PostMapping("/questions/{questionId}/unpublish")
    ApiResponse<QuestionData.AdminQuestionView> unpublish(
            @PathVariable long courseId,
            @PathVariable long questionId,
            @Valid @RequestBody QuestionData.UnpublishRequest body,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            Principal admin,
            HttpServletRequest request
    ) {
        String traceId = RequestIdFilter.currentRequestId(request);
        return ApiResponse.of(
                service.unpublish(Long.parseLong(admin.getName()), courseId, questionId, body, idempotencyKey, traceId),
                traceId);
    }

    /** 上传纯文本 UTF-8 CSV 进行逐行格式、归属与重复预警预检。 */
    @PostMapping("/question-imports/preview")
    ApiResponse<QuestionData.CsvPreviewView> previewCsv(
            @PathVariable long courseId,
            @RequestPart("file") MultipartFile file,
            Principal admin,
            HttpServletRequest request
    ) {
        return ApiResponse.of(
                service.previewCsv(Long.parseLong(admin.getName()), courseId, file),
                RequestIdFilter.currentRequestId(request));
    }

    /** 确认将已通过预检的 CSV 批次整批写入课程草稿题库。 */
    @PostMapping("/question-imports/confirm")
    ResponseEntity<ApiResponse<QuestionData.CsvConfirmView>> confirmCsv(
            @PathVariable long courseId,
            @Valid @RequestBody QuestionData.CsvConfirmRequest body,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            Principal admin,
            HttpServletRequest request
    ) {
        String traceId = RequestIdFilter.currentRequestId(request);
        var view = service.confirmCsv(Long.parseLong(admin.getName()), courseId, body, idempotencyKey, traceId);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(view, traceId));
    }
}

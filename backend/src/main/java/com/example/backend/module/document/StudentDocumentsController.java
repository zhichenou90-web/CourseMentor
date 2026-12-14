package com.example.backend.module.document;

import com.example.backend.common.api.ApiResponse;
import com.example.backend.common.web.MediaStreams;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;

/** 只向学生提供已发布且获准预览的课程资料及资料图示资产。 */
@RestController
@RequestMapping("/api/v1/courses/{courseId}")
class StudentDocumentsController {
    private final DocumentService documents;

    /** 注入统一执行课程、版本及授权校验的资料服务。 */
    StudentDocumentsController(DocumentService documents) {
        this.documents = documents;
    }

    /** 分页列出本课程可预览资料。 */
    @GetMapping("/documents")
    ApiResponse<?> list(@PathVariable long courseId, @RequestParam(required = false) Long chapterId,
                        @RequestParam(required = false) Long versionId,
                        @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int pageSize,
                        HttpServletRequest request) {
        DocumentController.checkPage(page, pageSize);
        return DocumentController.response(documents.studentList(courseId, chapterId, versionId, page, pageSize), request);
    }

    /** 在读取资料流时再次核对课程状态、当前版本及可预览许可，支持 HTTP Range 按需分片。 */
    @GetMapping("/documents/{documentId}/versions/{versionId}/preview")
    void preview(@PathVariable long courseId, @PathVariable long documentId, @PathVariable long versionId,
                 @RequestHeader HttpHeaders headers, HttpServletResponse response) throws IOException {
        var file = documents.studentPreview(courseId, documentId, versionId);
        MediaStreams.write(file.resource(), file.mediaType(), file.filename(), headers, response);
    }

    /** 在读取资料图示裁片时再次核对课程发布状态、当前正式版本及学生预览许可。 */
    @GetMapping("/document-assets/{assetId}")
    ResponseEntity<Resource> asset(@PathVariable long courseId, @PathVariable long assetId) {
        return DocumentController.image(documents.studentAsset(courseId, assetId));
    }
}

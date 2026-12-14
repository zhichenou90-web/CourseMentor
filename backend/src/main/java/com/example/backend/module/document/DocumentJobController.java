package com.example.backend.module.document;

import com.example.backend.common.api.ApiResponse;
import com.example.backend.common.web.MediaStreams;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;

import static com.example.backend.module.document.DocumentJobs.LEASE_HEADER;

/** 供 FastAPI 在有效任务租约内读取 PDF 原件、回报页级产物。 */
@RestController
@RequestMapping("/internal/v1/document-jobs/{jobId}/attempts/{attemptNo}")
class DocumentJobController {
    private final DocumentJobs jobs;

    /** 注入执行租约和解析回调校验服务。 */
    DocumentJobController(DocumentJobs jobs) {
        this.jobs = jobs;
    }

    /** 返回当前尝试及版本对应的解析清单。 */
    @GetMapping("/input")
    ApiResponse<?> input(@PathVariable long jobId, @PathVariable int attemptNo,
                         @RequestHeader(name = LEASE_HEADER, required = false) String lease, HttpServletRequest request) {
        return DocumentController.response(jobs.input(jobId, attemptNo, lease), request);
    }

    /** 读取冻结且获准外发的索引清单。 */
    @GetMapping("/index-input")
    ApiResponse<?> indexInput(@PathVariable long jobId, @PathVariable int attemptNo,
                              @RequestHeader(name = LEASE_HEADER, required = false) String lease, HttpServletRequest request) {
        return DocumentController.response(jobs.indexInput(jobId, attemptNo, lease), request);
    }

    /** 为具有当前尝试租约的 AI 服务下发原件（或转码后的预览 PDF），并附带原件格式标识。 */
    @GetMapping("/original")
    void original(@PathVariable long jobId, @PathVariable int attemptNo,
                  @RequestHeader(name = LEASE_HEADER, required = false) String lease,
                  @RequestHeader HttpHeaders headers, HttpServletResponse response) throws IOException {
        var file = jobs.original(jobId, attemptNo, lease);
        MediaStreams.write(file.resource(), file.mediaType(), file.filename(), headers,
                new MediaStreams.MapHeader("X-Source-Format", file.sourceFormat()), response);
    }

    /** 为具有当前尝试租约的 AI 服务下发已保存的标准 Markdown 文稿。 */
    @GetMapping("/markdown")
    void markdown(@PathVariable long jobId, @PathVariable int attemptNo,
                  @RequestHeader(name = LEASE_HEADER, required = false) String lease,
                  @RequestHeader HttpHeaders headers, HttpServletResponse response) throws IOException {
        var file = jobs.markdown(jobId, attemptNo, lease);
        MediaStreams.write(file.resource(), file.mediaType(), file.filename(), headers, response);
    }

    /** 接收解析、转标准 Markdown 或切片成功时的元数据、页级产物、标准 Markdown、候选切片、可选自动裁片与预览 PDF。 */
    @PutMapping(value = "/result", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ApiResponse<?> parsed(@PathVariable long jobId, @PathVariable int attemptNo,
                          @RequestHeader(name = LEASE_HEADER, required = false) String lease,
                          @Valid @RequestPart("metadata") DocumentData.Completion metadata,
                          @RequestPart(name = "pages", required = false) MultipartFile pages,
                          @RequestPart(name = "chunks", required = false) MultipartFile chunks,
                          @RequestPart(name = "assets", required = false) MultipartFile assets,
                          @RequestPart(name = "previewPdf", required = false) MultipartFile previewPdf,
                          @RequestPart(name = "markdown", required = false) MultipartFile markdown,
                          HttpServletRequest request) throws IOException {
        return DocumentController.response(jobs.complete(jobId, attemptNo, lease, metadata, pages, chunks, assets, previewPdf, markdown), request);
    }

    /** 接收解析失败或索引任务的结构化结果。 */
    @PutMapping(value = "/result", consumes = MediaType.APPLICATION_JSON_VALUE)
    ApiResponse<?> failure(@PathVariable long jobId, @PathVariable int attemptNo,
                           @RequestHeader(name = LEASE_HEADER, required = false) String lease,
                           @Valid @RequestBody DocumentData.Completion metadata, HttpServletRequest request) throws IOException {
        return DocumentController.response(jobs.complete(jobId, attemptNo, lease, metadata, null, null, null, null, null), request);
    }
}

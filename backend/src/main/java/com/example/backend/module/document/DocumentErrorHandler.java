package com.example.backend.module.document;

import com.example.backend.common.api.GlobalExceptionHandler;
import com.example.backend.common.web.RequestIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;

import java.io.IOException;
import java.util.Locale;

/** 将资料模块错误转换成统一问题详情，避免输出服务器文件路径。 */
@RestControllerAdvice(assignableTypes = {DocumentController.class, DocumentJobController.class, ChunkController.class, StudentDocumentsController.class})
@Order(Ordered.HIGHEST_PRECEDENCE)
class DocumentErrorHandler {
    private static final Logger log = LoggerFactory.getLogger(DocumentErrorHandler.class);
    /** 返回具体的资料校验或任务冲突错误。 */
    @ExceptionHandler(DocumentError.class)
    ResponseEntity<ProblemDetail> handle(DocumentError error, HttpServletRequest request) {
        return GlobalExceptionHandler.buildProblem(error.status, error.code.toLowerCase(Locale.ROOT).replace('_', '-'),
                "资料操作未完成", error.getMessage(), error.code, RequestIdFilter.currentRequestId(request));
    }

    /** 处理非法课程标识、分页或缺失的上传部件。 */
    @ExceptionHandler({MethodArgumentTypeMismatchException.class, MissingServletRequestPartException.class})
    ResponseEntity<ProblemDetail> invalid(HttpServletRequest request) {
        return handle(new DocumentError(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "请检查路径参数和上传表单字段。"), request);
    }

    /** 将资料文件访问异常转换成不含机器路径的错误，同时记录服务端堆栈日志。 */
    @ExceptionHandler(IOException.class)
    ResponseEntity<ProblemDetail> storage(IOException ex, HttpServletRequest request) {
        log.error("Document storage IO error requestId={} uri={}",
                RequestIdFilter.currentRequestId(request), request.getRequestURI(), ex);
        return handle(new DocumentError(HttpStatus.SERVICE_UNAVAILABLE, "DOCUMENT_STORAGE_UNAVAILABLE",
                "暂时无法读写资料文件，请检查本地存储。"), request);
    }
}

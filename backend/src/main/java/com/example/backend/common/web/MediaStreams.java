package com.example.backend.common.web;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRange;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardOpenOption;
import java.util.List;

/** 为 PDF、文档预览流与多媒体提供支持 HTTP Range（206 Partial Content）的安全流式输出工具。 */
public final class MediaStreams {
    /** 工具类禁止实例化。 */
    private MediaStreams() {}

    /** 按请求头中的 Range 字节区间直接写出完整资源（200）或局部切片（206），越界时返回 416。 */
    public static void write(Resource resource, MediaType mediaType, String filename,
                             HttpHeaders requestHeaders, HttpServletResponse response) throws IOException {
        write(resource, mediaType, filename, requestHeaders, null, response);
    }

    /** 支持附加响应头（如 X-Source-Format）的 Range 分片流式写出方法。 */
    public static void write(Resource resource, MediaType mediaType, String filename,
                             HttpHeaders requestHeaders, MapHeader extraHeader,
                             HttpServletResponse response) throws IOException {
        long len = resource.contentLength();
        String disposition = ContentDisposition.inline()
                .filename((filename == null || filename.isBlank()) ? "document" : filename, StandardCharsets.UTF_8)
                .build().toString();
        List<HttpRange> ranges = requestHeaders == null ? List.of() : requestHeaders.getRange();

        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setHeader(HttpHeaders.ACCEPT_RANGES, "bytes");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Content-Security-Policy", "default-src 'none'");
        if (extraHeader != null) {
            response.setHeader(extraHeader.name(), extraHeader.value());
        }

        if (!ranges.isEmpty()) {
            if (len <= 0L) {
                response.setStatus(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE.value());
                response.setHeader(HttpHeaders.CONTENT_RANGE, "bytes */0");
                return;
            }
            long start;
            long end;
            try {
                HttpRange first = ranges.get(0);
                start = first.getRangeStart(len);
                end = first.getRangeEnd(len);
                if (start < 0 || start >= len || end < start) {
                    response.setStatus(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE.value());
                    response.setHeader(HttpHeaders.CONTENT_RANGE, "bytes */" + len);
                    return;
                }
            } catch (IllegalArgumentException ex) {
                response.setStatus(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE.value());
                response.setHeader(HttpHeaders.CONTENT_RANGE, "bytes */" + len);
                return;
            }

            long sliceLen = end - start + 1;
            response.setStatus(HttpStatus.PARTIAL_CONTENT.value());
            response.setContentType(mediaType.toString());
            response.setContentLengthLong(sliceLen);
            response.setHeader(HttpHeaders.CONTENT_RANGE, "bytes " + start + "-" + end + "/" + len);
            response.setHeader(HttpHeaders.CONTENT_DISPOSITION, disposition);
            writeRange(resource, start, sliceLen, response.getOutputStream());
            return;
        }

        response.setStatus(HttpStatus.OK.value());
        response.setContentType(mediaType.toString());
        response.setContentLengthLong(len);
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION, disposition);
        writeRange(resource, 0L, len, response.getOutputStream());
    }

    /** 使用零拷贝随机定位读取指定字节区间，避免将大文件整包载入堆内存。 */
    private static void writeRange(Resource resource, long start, long sliceLen, OutputStream out) throws IOException {
        if (sliceLen <= 0L) return;
        if (resource.isFile()) {
            try (FileChannel ch = FileChannel.open(resource.getFile().toPath(), StandardOpenOption.READ)) {
                ch.position(start);
                byte[] buf = new byte[64 * 1024];
                ByteBuffer bb = ByteBuffer.wrap(buf);
                long remaining = sliceLen;
                while (remaining > 0) {
                    bb.clear();
                    bb.limit((int) Math.min(buf.length, remaining));
                    int read = ch.read(bb);
                    if (read <= 0) break;
                    out.write(buf, 0, read);
                    remaining -= read;
                }
                return;
            }
        }
        try (InputStream in = resource.getInputStream()) {
            in.skipNBytes(start);
            byte[] buf = new byte[64 * 1024];
            long remaining = sliceLen;
            while (remaining > 0) {
                int read = in.read(buf, 0, (int) Math.min(buf.length, remaining));
                if (read <= 0) break;
                out.write(buf, 0, read);
                remaining -= read;
            }
        }
    }

    /** 附加自定义响应头的键值对。 */
    public record MapHeader(String name, String value) {}
}

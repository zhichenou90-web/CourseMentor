package com.example.backend.module.document;

import com.example.backend.config.AppProperties;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** 管理受控的课程资料原件（PDF/PPTX/DOCX/MD/TXT/图片）、转码预览 PDF 与页级解析产物，存储路径仅使用服务端生成的键。 */
@Component
public class DocumentFiles {
    static final int MAX_PDF_BYTES = 100 * 1024 * 1024;
    static final int MAX_IMAGE_ORIGINAL_BYTES = 20 * 1024 * 1024;
    static final int MAX_TEXT_ORIGINAL_BYTES = 10 * 1024 * 1024;
    static final int MAX_PAGES = 500;
    static final int MAX_PARSED_BYTES = 8 * 1024 * 1024;
    static final int MAX_MARKDOWN_BYTES = 16 * 1024 * 1024;
    static final int MAX_ASSET_BYTES = 4 * 1024 * 1024;
    private final Path root;
    // 解析产物按唯一文件键保存，缓存只持有页签，不持有教材正文。
    private final org.springframework.util.ConcurrentLruCache<String, java.util.Map<Integer, String>> pageLabels =
            new org.springframework.util.ConcurrentLruCache<>(64, this::extractPrintedPages);

    /** 仅向调用方返回已授权版本的页签，不暴露存储键。 */
    public java.util.Map<Integer, String> printedPages(String key) {
        return key == null ? java.util.Map.of() : pageLabels.get(key);
    }

    /** 优先使用显式页签。仅连续三页的独立数字页眉与物理页同步递增时，接受推断页码。 */
    private java.util.Map<Integer, String> extractPrintedPages(String key) {
        var labels = new java.util.HashMap<Integer, String>();
        int consecutive = 0;
        int previous = -1;
        try {
            for (var page : readPages(key)) {
                if (page.printedPageLabel() != null && !page.printedPageLabel().isBlank()) {
                    labels.put(page.pdfPage(), page.printedPageLabel());
                }
                String first = page.text().stripLeading().lines().findFirst().orElse("").strip();
                if (!first.matches("[1-9][0-9]{0,4}")) {
                    consecutive = 0;
                    continue;
                }
                int printed = Integer.parseInt(first);
                consecutive = printed == previous + 1 ? consecutive + 1 : 1;
                previous = printed;
                if (consecutive >= 3) {
                    for (int offset = 0; offset < 3; offset++) {
                        labels.putIfAbsent(page.pdfPage() - offset, Integer.toString(printed - offset));
                    }
                }
            }
        } catch (IOException | RuntimeException ex) {
            // 旧版本解析产物不可用时仍允许按原件物理页定位。
            return java.util.Map.of();
        }
        return java.util.Map.copyOf(labels);
    }

    private final ObjectMapper json;

    /** 从业务配置解析数据目录，并注入页级 JSON 编解码器。 */
    DocumentFiles(AppProperties properties, ObjectMapper json) {
        this.root = Path.of(properties.getStorage().getDataRoot()).toAbsolutePath().normalize();
        this.json = json;
    }

    /** 保存普通产物文件的存储键及内容摘要。 */
    record Stored(String key, String digest) {}

    /** 保存原件存储键、内容摘要及经魔数/结构核验后的规范格式标识。 */
    record StoredOriginal(String key, String digest, String sourceFormat) {}

    /** 分块流式写入临时文件并校验魔数/结构/编码与格式大小上限，避免大文件整包占满堆内存。 */
    StoredOriginal saveOriginal(MultipartFile file) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new DocumentError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_PDF", "请选择非空资料文件。");
        }
        if (file.getSize() > MAX_PDF_BYTES) {
            throw new DocumentError(HttpStatus.PAYLOAD_TOO_LARGE, "PAYLOAD_TOO_LARGE",
                    "单个资料文件最大为 " + (MAX_PDF_BYTES / (1024 * 1024)) + " MiB。");
        }
        Path rawDir = root.resolve("raw");
        Files.createDirectories(rawDir);
        Path temporary = Files.createTempFile(rawDir, "incoming-", ".tmp");
        try {
            MessageDigest md;
            try {
                md = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException ex) {
                throw new IllegalStateException("无法计算资料摘要", ex);
            }
            byte[] header = new byte[16];
            int headerLen = 0;
            long total = 0L;
            byte[] buffer = new byte[64 * 1024];
            try (InputStream in = file.getInputStream(); OutputStream out = Files.newOutputStream(temporary)) {
                int read;
                while ((read = in.read(buffer)) != -1) {
                    if (headerLen < header.length) {
                        int take = Math.min(header.length - headerLen, read);
                        System.arraycopy(buffer, 0, header, headerLen, take);
                        headerLen += take;
                    }
                    total += read;
                    if (total > MAX_PDF_BYTES) {
                        throw new DocumentError(HttpStatus.PAYLOAD_TOO_LARGE, "PAYLOAD_TOO_LARGE",
                                "单个资料文件最大为 " + (MAX_PDF_BYTES / (1024 * 1024)) + " MiB。");
                    }
                    md.update(buffer, 0, read);
                    out.write(buffer, 0, read);
                }
            }
            if (total == 0L) {
                throw new DocumentError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_PDF", "请选择非空资料文件。");
            }

            DetectedFormat detected = detectOriginalFormat(file.getOriginalFilename(), header, headerLen, total, temporary);
            String key = "raw/" + UUID.randomUUID() + "." + detected.extension();
            Path target = path(key);
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
            return new StoredOriginal(key, HexFormat.of().formatHex(md.digest()), detected.sourceFormat());
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /** 保存后台由 PPTX/DOCX 转换出的预览用 PDF 至受控目录（与 raw/ 原件分离）。 */
    Stored savePreviewPdf(MultipartFile file) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new DocumentError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_PDF", "预览 PDF 不能为空。");
        }
        if (file.getSize() > MAX_PDF_BYTES) {
            throw new DocumentError(HttpStatus.PAYLOAD_TOO_LARGE, "PAYLOAD_TOO_LARGE", "预览 PDF 超出大小上限。");
        }
        String key = "parsed/preview/" + UUID.randomUUID() + ".pdf";
        Path target = path(key);
        Files.createDirectories(target.getParent());
        Path temporary = Files.createTempFile(target.getParent(), "preview-", ".tmp");
        try {
            MessageDigest md;
            try {
                md = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException ex) {
                throw new IllegalStateException("无法计算预览文件摘要", ex);
            }
            byte[] header = new byte[5];
            int headerLen = 0;
            long total = 0L;
            byte[] buffer = new byte[64 * 1024];
            try (InputStream in = file.getInputStream(); OutputStream out = Files.newOutputStream(temporary)) {
                int read;
                while ((read = in.read(buffer)) != -1) {
                    if (headerLen < 5) {
                        int take = Math.min(5 - headerLen, read);
                        System.arraycopy(buffer, 0, header, headerLen, take);
                        headerLen += take;
                        if (headerLen == 5 && !"%PDF-".equals(new String(header, StandardCharsets.US_ASCII))) {
                            throw new DocumentError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_PDF", "转码预览 PDF 文件头无效。");
                        }
                    }
                    total += read;
                    if (total > MAX_PDF_BYTES) {
                        throw new DocumentError(HttpStatus.PAYLOAD_TOO_LARGE, "PAYLOAD_TOO_LARGE", "预览 PDF 超出大小上限。");
                    }
                    md.update(buffer, 0, read);
                    out.write(buffer, 0, read);
                }
            }
            if (total == 0L || headerLen < 5 || !"%PDF-".equals(new String(header, StandardCharsets.US_ASCII))) {
                throw new DocumentError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_PDF", "转码预览 PDF 内容无效。");
            }
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
            return new Stored(key, HexFormat.of().formatHex(md.digest()));
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /** 依据文件魔数、OOXML 包内结构及 UTF-8 文本规则判定并校验资料格式。 */
    private static DetectedFormat detectOriginalFormat(String originalFilename, byte[] header, int headerLen,
                                                       long totalBytes, Path tempFile) throws IOException {
        if (headerLen >= 5 && "%PDF-".equals(new String(header, 0, 5, StandardCharsets.US_ASCII))) {
            return new DetectedFormat("PDF", "pdf");
        }
        String imgSuffix = headerLen >= 3 ? detectImageSuffix(java.util.Arrays.copyOf(header, headerLen)) : null;
        if (imgSuffix != null) {
            if (totalBytes > MAX_IMAGE_ORIGINAL_BYTES) {
                throw new DocumentError(HttpStatus.PAYLOAD_TOO_LARGE, "PAYLOAD_TOO_LARGE",
                        "图片资料最大为 " + (MAX_IMAGE_ORIGINAL_BYTES / (1024 * 1024)) + " MiB。");
            }
            return new DetectedFormat("IMAGE", imgSuffix);
        }
        if (headerLen >= 4 && header[0] == 0x50 && header[1] == 0x4B && header[2] == 0x03 && header[3] == 0x04) {
            String officeFmt = inspectOoxmlPackage(tempFile);
            if ("PPTX".equals(officeFmt)) return new DetectedFormat("PPTX", "pptx");
            if ("DOCX".equals(officeFmt)) return new DetectedFormat("DOCX", "docx");
            throw new DocumentError(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "INVALID_PDF",
                    "仅支持标准 PPTX 或 DOCX 文档，不支持其他压缩包文件。");
        }

        String lowerName = originalFilename == null ? "" : originalFilename.toLowerCase(Locale.ROOT);
        if (lowerName.endsWith(".md") || lowerName.endsWith(".markdown") || lowerName.endsWith(".txt")) {
            if (totalBytes > MAX_TEXT_ORIGINAL_BYTES) {
                throw new DocumentError(HttpStatus.PAYLOAD_TOO_LARGE, "PAYLOAD_TOO_LARGE",
                        "文本/Markdown 资料最大为 " + (MAX_TEXT_ORIGINAL_BYTES / (1024 * 1024)) + " MiB。");
            }
            byte[] textBytes = Files.readAllBytes(tempFile);
            validateUtf8Text(textBytes);
            return lowerName.endsWith(".txt") ? new DetectedFormat("TXT", "txt") : new DetectedFormat("MD", "md");
        }

        throw new DocumentError(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "INVALID_PDF",
                "暂不支持该文件格式，请上传 PDF、PPTX、DOCX、Markdown、TXT 或常见图片（PNG/JPEG/WebP）。");
    }

    /** 仅扫描 ZIP 条目名以识别 PPTX 或 DOCX，不解压大文件避免 ZIP 炸弹风险。 */
    private static String inspectOoxmlPackage(Path zipFile) throws IOException {
        boolean hasPptx = false;
        boolean hasDocx = false;
        int entryCount = 0;
        try (ZipInputStream zis = new ZipInputStream(Files.newInputStream(zipFile))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (++entryCount > 20_000) break;
                String name = entry.getName();
                if ("ppt/presentation.xml".equalsIgnoreCase(name)) {
                    hasPptx = true;
                    break;
                }
                if ("word/document.xml".equalsIgnoreCase(name)) {
                    hasDocx = true;
                    break;
                }
            }
        } catch (IOException ex) {
            throw new DocumentError(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "INVALID_PDF", "Office 文档结构已损坏，无法读取。");
        }
        if (hasPptx) return "PPTX";
        if (hasDocx) return "DOCX";
        return null;
    }

    /** 核验文本文件为合法 UTF-8 且不含空字节或全部为空白。 */
    private static void validateUtf8Text(byte[] bytes) {
        for (byte b : bytes) {
            if (b == 0) {
                throw new DocumentError(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "INVALID_PDF", "文本资料包含非法二进制空字节。");
            }
        }
        try {
            String text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
            if (text.isBlank()) {
                throw new DocumentError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_PDF", "文本资料正文不能为空。");
            }
        } catch (CharacterCodingException ex) {
            throw new DocumentError(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "INVALID_PDF", "请使用 UTF-8 编码保存 Markdown 或 TXT 资料。");
        }
    }

    /** 将原始资料格式映射为前端阅读器渲染类型（PDF / MARKDOWN / TEXT / IMAGE）。 */
    public static String previewTypeOf(String sourceFormat) {
        if (sourceFormat == null) return "PDF";
        return switch (sourceFormat.toUpperCase(Locale.ROOT)) {
            case "MD" -> "MARKDOWN";
            case "TXT" -> "TEXT";
            case "IMAGE" -> "IMAGE";
            default -> "PDF";
        };
    }

    /** 根据受控存储键后缀推断响应媒体类型。 */
    public static MediaType mediaTypeForKey(String key) {
        if (key == null) return MediaType.APPLICATION_PDF;
        String lower = key.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".pptx")) {
            return MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.presentationml.presentation");
        }
        if (lower.endsWith(".docx")) {
            return MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.wordprocessingml.document");
        }
        if (lower.endsWith(".md")) {
            return new MediaType("text", "markdown", StandardCharsets.UTF_8);
        }
        if (lower.endsWith(".txt")) {
            return new MediaType("text", "plain", StandardCharsets.UTF_8);
        }
        if (lower.endsWith(".png")) return MediaType.IMAGE_PNG;
        if (lower.endsWith(".jpg")) return MediaType.IMAGE_JPEG;
        if (lower.endsWith(".webp")) return MediaType.parseMediaType("image/webp");
        return MediaType.APPLICATION_PDF;
    }

    /** 检查页级产物结构，要求页序连续并且至少有一页包含正文。 */
    List<DocumentData.ParsedPage> decodePages(MultipartFile pages) throws IOException {
        if (pages == null || pages.isEmpty() || pages.getSize() > MAX_PARSED_BYTES) throw invalidPages();
        DocumentData.ParsedPage[] values;
        try {
            values = json.readValue(pages.getBytes(), DocumentData.ParsedPage[].class);
        } catch (tools.jackson.core.JacksonException ex) {
            throw invalidPages();
        }
        if (values == null || values.length == 0 || values.length > MAX_PAGES) throw invalidPages();
        boolean hasText = false;
        for (int i = 0; i < values.length; i++) {
            var page = values[i];
            if (page == null || page.pdfPage() != i + 1 || page.text() == null || page.text().length() > 60_000
                    || (page.printedPageLabel() != null && page.printedPageLabel().length() > 32)
                    || page.warnings() == null || page.warnings().size() > 8
                    || page.warnings().stream().anyMatch(warning -> warning == null || warning.length() > 200)) {
                throw invalidPages();
            }
            hasText |= !page.text().isBlank();
        }
        if (!hasText) throw invalidPages();
        return List.of(values);
    }

    /** 将已校验的页级结果写成独立文件，并返回内容摘要。 */
    Stored saveParsed(List<DocumentData.ParsedPage> pages) throws IOException {
        byte[] content = json.writeValueAsBytes(pages);
        if (content.length > MAX_PARSED_BYTES) throw invalidPages();
        return write("parsed", "json", content);
    }

    /** 读取已由业务数据库关联的解析文件。 */
    List<DocumentData.ParsedPage> readPages(String key) throws IOException {
        if (key == null) {
            throw new DocumentError(HttpStatus.CONFLICT, "DOCUMENT_NOT_PARSED", "此版本还没有可查看的解析结果。");
        }
        return List.of(json.readValue(Files.readAllBytes(path(key)), DocumentData.ParsedPage[].class));
    }

    /** 校验图片魔数和大小上限，将自动裁切或上传的资料图示写入受控目录。 */
    Stored saveAsset(byte[] content) throws IOException {
        if (content == null || content.length == 0 || content.length > MAX_ASSET_BYTES) {
            throw new DocumentError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_ASSET", "图示裁片为空或超过 4 MiB 上限。");
        }
        String suffix = detectImageSuffix(content);
        if (suffix == null) {
            throw new DocumentError(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "INVALID_ASSET", "图示裁片仅支持 PNG、JPEG 或 WebP 格式。");
        }
        return write("parsed/assets", suffix, content);
    }

    /** 校验并保存标准 Markdown 文本稿至受控目录，返回存储键和摘要。 */
    Stored saveMarkdown(String content) throws IOException {
        if (content == null || content.isBlank()) {
            throw new DocumentError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_MARKDOWN", "标准 Markdown 正文不能为空。");
        }
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_MARKDOWN_BYTES) {
            throw new DocumentError(HttpStatus.PAYLOAD_TOO_LARGE, "PAYLOAD_TOO_LARGE", "标准 Markdown 文稿超出 16 MiB 上限。");
        }
        validateUtf8Text(bytes);
        return write("parsed/markdown", "md", bytes);
    }

    /** 校验并保存回调上传的标准 Markdown 文件至受控目录。 */
    Stored saveMarkdown(MultipartFile file) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new DocumentError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_MARKDOWN", "回调标准 Markdown 文件不能为空。");
        }
        if (file.getSize() > MAX_MARKDOWN_BYTES) {
            throw new DocumentError(HttpStatus.PAYLOAD_TOO_LARGE, "PAYLOAD_TOO_LARGE", "回调标准 Markdown 文件超出 16 MiB 上限。");
        }
        byte[] bytes = file.getBytes();
        validateUtf8Text(bytes);
        return write("parsed/markdown", "md", bytes);
    }

    /** 将直接上传的 Markdown 原件复制一份作为标准 Markdown 初始文稿，避免再次调用云端转码。 */
    Stored copyOriginalAsMarkdown(String originalKey) throws IOException {
        String text = Files.readString(path(originalKey), StandardCharsets.UTF_8);
        return saveMarkdown(text);
    }

    /** 读取已关联的标准 Markdown 文稿全文，未生成时明确返回状态冲突。 */
    String readMarkdown(String key) throws IOException {
        if (key == null || key.isBlank()) {
            throw new DocumentError(HttpStatus.CONFLICT, "MARKDOWN_NOT_READY", "当前版本尚未生成标准 Markdown 文稿。");
        }
        Path target = path(key);
        if (!Files.isRegularFile(target)) throw DocumentError.missing();
        return Files.readString(target, StandardCharsets.UTF_8);
    }

    /** 返回标准 Markdown 文稿只读文件资源，供内部切分任务下发给 AI 服务。 */
    FileSystemResource markdownResource(String key) {
        if (key == null || key.isBlank()) {
            throw new DocumentError(HttpStatus.CONFLICT, "MARKDOWN_NOT_READY", "当前版本尚未生成标准 Markdown 文稿。");
        }
        Path target = path(key);
        if (!Files.isRegularFile(target)) throw DocumentError.missing();
        return new FileSystemResource(target);
    }

    /** 读取已登记的资料图片资产文件。 */
    FileSystemResource asset(String key) {
        Path target = path(key);
        if (!Files.isRegularFile(target)) throw DocumentError.missing();
        return new FileSystemResource(target);
    }

    /** 根据受控存储键后缀推断图片响应媒体类型。 */
    static MediaType assetMediaType(String key) {
        if (key != null && key.endsWith(".jpg")) return MediaType.IMAGE_JPEG;
        if (key != null && key.endsWith(".webp")) return MediaType.parseMediaType("image/webp");
        return MediaType.IMAGE_PNG;
    }

    /** 通过文件头魔数校验图片格式，防止伪造后缀文件落盘。 */
    private static String detectImageSuffix(byte[] bytes) {
        if (bytes.length >= 8 && bytes[0] == (byte) 0x89 && bytes[1] == 0x50 && bytes[2] == 0x4E && bytes[3] == 0x47) {
            return "png";
        }
        if (bytes.length >= 3 && bytes[0] == (byte) 0xFF && bytes[1] == (byte) 0xD8 && bytes[2] == (byte) 0xFF) {
            return "jpg";
        }
        if (bytes.length >= 12 && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P') {
            return "webp";
        }
        return null;
    }

    /** 返回由资料或内部任务记录定位的原件或预览 PDF 文件。 */
    FileSystemResource original(String key) {
        Path path = path(key);
        if (!Files.isRegularFile(path)) throw DocumentError.missing();
        return new FileSystemResource(path);
    }

    /** 清理本次请求生成但没有被数据库采用的暂存文件。 */
    void removeUnused(Stored file) {
        removeUnusedKey(file == null ? null : file.key());
    }

    /** 清理未被采用的原始资料暂存文件。 */
    void removeUnused(StoredOriginal file) {
        removeUnusedKey(file == null ? null : file.key());
    }

    /** 按受控键删除未引用的暂存文件。 */
    private void removeUnusedKey(String key) {
        if (key == null) return;
        try {
            Files.deleteIfExists(path(key));
        } catch (IOException ex) {
            org.slf4j.LoggerFactory.getLogger(DocumentFiles.class).warn("未引用的本地资料文件清理失败");
        }
    }

    /** 写入同目录的临时文件后原子移动，避免读取到半写入的内容。 */
    private Stored write(String dir, String suffix, byte[] content) throws IOException {
        String key = dir + "/" + UUID.randomUUID() + "." + suffix;
        Path target = path(key);
        Files.createDirectories(target.getParent());
        Path temporary = Files.createTempFile(target.getParent(), "incoming-", ".tmp");
        try {
            Files.write(temporary, content);
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temporary);
        }
        return new Stored(key, digest(content));
    }

    /** 只接受生成过的受控存储键形状，防止路径穿越攻击。 */
    private Path path(String key) {
        if (key == null || !key.matches("(raw/[a-f0-9-]{36}\\.(pdf|pptx|docx|md|txt|png|jpg|webp)|parsed/[a-f0-9-]{36}\\.json|parsed/preview/[a-f0-9-]{36}\\.pdf|parsed/markdown/[a-f0-9-]{36}\\.md|parsed/assets/[a-f0-9-]{36}\\.(png|jpg|webp))")) {
            throw DocumentError.missing();
        }
        return root.resolve(key);
    }

    /** 为幂等上传、结果去重生成稳定的内容摘要。 */
    static String digest(byte[] value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("无法计算资料摘要", ex);
        }
    }

    /** 表示解析产物格式、页数或长度不符合约定。 */
    private static DocumentError invalidPages() {
        return new DocumentError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_PARSED_PAGES", "解析页内容或页码不符合约定。");
    }

    /** 记录校验通过后的标准原件格式与存储扩展名。 */
    private record DetectedFormat(String sourceFormat, String extension) {}
}

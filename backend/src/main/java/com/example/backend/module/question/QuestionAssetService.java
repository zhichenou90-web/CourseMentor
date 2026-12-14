package com.example.backend.module.question;

import com.example.backend.config.AppProperties;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Statement;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** 负责题库静态图片的上传校验、本地受控落盘与按课程归属鉴权的原图读取（全程不进入向量库）。 */
@Service
public class QuestionAssetService {
    private static final long MAX_IMAGE_BYTES = 5L * 1024 * 1024;
    private final JdbcTemplate db;
    private final Path storageRoot;

    /** 注入数据库模板与本地数据根目录配置。 */
    public QuestionAssetService(JdbcTemplate db, AppProperties properties) {
        this.db = db;
        this.storageRoot = Path.of(properties.getStorage().getDataRoot()).toAbsolutePath().normalize();
    }

    /** 校验并保存题目配图（PNG/JPG/WEBP，上限 5 MiB），返回课程内资产元数据。 */
    public QuestionData.AssetView upload(long courseId, MultipartFile file, String altText) {
        if (db.queryForList("SELECT id FROM course WHERE id = ?", Long.class, courseId).isEmpty()) {
            throw QuestionError.notFound();
        }
        if (file == null || file.isEmpty()) {
            throw new QuestionError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "请先选择或粘贴一张题目图片。");
        }
        if (file.getSize() > MAX_IMAGE_BYTES) {
            throw new QuestionError(HttpStatus.PAYLOAD_TOO_LARGE, "PAYLOAD_TOO_LARGE", "单张题库图片不能超过 5 MiB。");
        }
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException ex) {
            throw new QuestionError(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "无法读取上传的图片内容。");
        }
        ImageKind kind = detectImageKind(bytes);
        if (kind == null) {
            throw new QuestionError(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_MEDIA_TYPE",
                    "仅支持 PNG、JPG 或 WEBP 格式的图片。");
        }
        String cleanAlt = altText == null || altText.isBlank() ? null : altText.strip();
        if (cleanAlt != null && cleanAlt.length() > 512) {
            throw new QuestionError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "图片简述不能超过 512 个字符。");
        }

        String fileKey = "raw/questions/" + UUID.randomUUID() + "." + kind.ext;
        Path dest = storageRoot.resolve(fileKey);
        try {
            Files.createDirectories(dest.getParent());
            Files.write(dest, bytes);
        } catch (IOException ex) {
            throw new QuestionError(HttpStatus.INTERNAL_SERVER_ERROR, "STORAGE_ERROR", "题目图片保存失败，请稍后重试。");
        }

        var keys = new GeneratedKeyHolder();
        try {
            db.update(conn -> {
                var ps = conn.prepareStatement(
                        "INSERT INTO question_asset(course_id, file_key, mime_type, alt_text) VALUES (?, ?, ?, ?)",
                        Statement.RETURN_GENERATED_KEYS);
                ps.setLong(1, courseId);
                ps.setString(2, fileKey);
                ps.setString(3, kind.mimeType);
                ps.setString(4, cleanAlt);
                return ps;
            }, keys);
        } catch (RuntimeException | Error ex) {
            try {
                Files.deleteIfExists(dest);
            } catch (IOException ignored) {
                // 忽略磁盘清理时的二次异常，保留原始异常抛出
            }
            throw ex;
        }
        long assetId = Objects.requireNonNull(keys.getKey()).longValue();
        return new QuestionData.AssetView(Long.toString(assetId), Long.toString(courseId), kind.mimeType, cleanAlt);
    }

    /** 管理员读取本课程下的任意题库图片原图。 */
    public AssetResource loadForAdmin(long courseId, long assetId) {
        return loadAssetFile(courseId, assetId);
    }

    /** 学生读取已发布课程中当前发布题目或本人已作答历史版本所引用的题库图片，禁止越权或读取下架内容。 */
    public AssetResource loadForStudent(long studentId, long courseId, long assetId) {
        var statuses = db.queryForList("SELECT status FROM course WHERE id = ?", String.class, courseId);
        if (statuses.isEmpty() || !"PUBLISHED".equals(statuses.get(0))) {
            throw QuestionError.notFound();
        }
        String needle = Long.toString(assetId);
        List<Long> referenced = db.queryForList("""
                SELECT v.id
                FROM question q
                JOIN question_version v
                  ON v.course_id = q.course_id AND v.question_id = q.id
                WHERE q.course_id = ? AND q.availability_status = 'ACTIVE' AND q.current_version_id IS NOT NULL
                  AND (
                    (v.id = q.current_version_id AND v.review_status = 'APPROVED')
                    OR EXISTS (
                      SELECT 1 FROM answer_attempt a
                      WHERE a.student_id = ? AND a.course_id = q.course_id
                        AND a.question_id = q.id AND a.question_version_id = v.id
                    )
                  )
                  AND (
                    JSON_SEARCH(v.stem_images_json, 'one', ?) IS NOT NULL
                    OR JSON_SEARCH(v.explanation_images_json, 'one', ?) IS NOT NULL
                    OR JSON_SEARCH(v.options_json, 'one', ?, NULL, '$[*].imageAssetId') IS NOT NULL
                  )
                LIMIT 1
                """, Long.class, courseId, studentId, needle, needle, needle);
        if (referenced.isEmpty()) {
            throw QuestionError.notFound();
        }
        return loadAssetFile(courseId, assetId);
    }

    /** 批量校验资产标识全部属于目标课程，并返回资产 ID 到替代文本的映射。 */
    public Map<String, String> verifyAndLoadAltTexts(long courseId, Collection<String> assetIds) {
        if (assetIds == null || assetIds.isEmpty()) {
            return Map.of();
        }
        List<Long> parsedIds = assetIds.stream().distinct().map(QuestionAssetService::parsePositiveId).toList();
        String placeholders = String.join(",", java.util.Collections.nCopies(parsedIds.size(), "?"));
        Object[] params = new Object[parsedIds.size() + 1];
        params[0] = courseId;
        for (int i = 0; i < parsedIds.size(); i++) params[i + 1] = parsedIds.get(i);

        Map<String, String> found = new LinkedHashMap<>();
        db.query("SELECT id, alt_text FROM question_asset WHERE course_id = ? AND id IN (" + placeholders + ")",
                rs -> {
                    found.put(rs.getString("id"), rs.getString("alt_text"));
                }, params);
        if (found.size() != parsedIds.size()) {
            throw new QuestionError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED",
                    "引用的部分题目图片不存在或不属于当前课程。");
        }
        return found;
    }

    /** 批量按课程读取图片替代文本（用于展示阶段宽容回填，忽略缺失项）。 */
    public Map<String, String> loadAltTextsLenient(long courseId, Collection<String> assetIds) {
        if (assetIds == null || assetIds.isEmpty()) {
            return Map.of();
        }
        List<Long> parsedIds = assetIds.stream().distinct()
                .filter(id -> id != null && id.matches("^[1-9][0-9]{0,18}$"))
                .map(Long::parseLong)
                .toList();
        if (parsedIds.isEmpty()) return Map.of();
        String placeholders = String.join(",", java.util.Collections.nCopies(parsedIds.size(), "?"));
        Object[] params = new Object[parsedIds.size() + 1];
        params[0] = courseId;
        for (int i = 0; i < parsedIds.size(); i++) params[i + 1] = parsedIds.get(i);
        Map<String, String> found = new LinkedHashMap<>();
        db.query("SELECT id, alt_text FROM question_asset WHERE course_id = ? AND id IN (" + placeholders + ")",
                rs -> {
                    found.put(rs.getString("id"), rs.getString("alt_text"));
                }, params);
        return found;
    }

    /** 依据文件魔数识别并校验真实图片类型，防止伪造后缀上传。 */
    private static ImageKind detectImageKind(byte[] bytes) {
        if (bytes.length >= 8
                && (bytes[0] & 0xFF) == 0x89 && bytes[1] == 0x50 && bytes[2] == 0x4E && bytes[3] == 0x47
                && bytes[4] == 0x0D && bytes[5] == 0x0A && bytes[6] == 0x1A && bytes[7] == 0x0A) {
            return ImageKind.PNG;
        }
        if (bytes.length >= 3
                && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8 && (bytes[2] & 0xFF) == 0xFF) {
            return ImageKind.JPG;
        }
        if (bytes.length >= 12
                && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P') {
            return ImageKind.WEBP;
        }
        return null;
    }

    /** 按严格路径正则从受控本地目录加载图片文件，阻止目录穿越。 */
    private AssetResource loadAssetFile(long courseId, long assetId) {
        List<DbAsset> rows = db.query(
                "SELECT file_key, mime_type FROM question_asset WHERE course_id = ? AND id = ?",
                (rs, n) -> new DbAsset(rs.getString("file_key"), rs.getString("mime_type")),
                courseId, assetId);
        if (rows.isEmpty()) throw QuestionError.notFound();
        String key = rows.get(0).fileKey();
        if (key == null || !key.matches("raw/questions/[a-f0-9-]{36}\\.(png|jpg|webp)")) {
            throw QuestionError.notFound();
        }
        Path file = storageRoot.resolve(key);
        if (!Files.isRegularFile(file)) throw QuestionError.notFound();
        return new AssetResource(new FileSystemResource(file), MediaType.parseMediaType(rows.get(0).mimeType()));
    }

    /** 将字符串标识解析为正整数主键，格式非法时抛出校验异常。 */
    static long parsePositiveId(String value) {
        if (value == null || !value.matches("^[1-9][0-9]{0,18}$")) {
            throw new QuestionError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "存在无效的资源标识。");
        }
        return Long.parseLong(value);
    }

    /** 承载可返回给浏览器的图片文件资源及媒体类型。 */
    public record AssetResource(FileSystemResource resource, MediaType mediaType) {}

    /** 封装数据库中的图片文件键与 MIME 类型。 */
    private record DbAsset(String fileKey, String mimeType) {}

    /** 定义受支持的题库图片格式、后缀与 MIME 类型。 */
    private enum ImageKind {
        PNG("png", "image/png"),
        JPG("jpg", "image/jpeg"),
        WEBP("webp", "image/webp");

        final String ext;
        final String mimeType;

        /** 初始化图片格式元数据。 */
        ImageKind(String ext, String mimeType) {
            this.ext = ext;
            this.mimeType = mimeType;
        }
    }
}

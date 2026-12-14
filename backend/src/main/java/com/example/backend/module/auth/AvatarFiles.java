package com.example.backend.module.auth;

import com.example.backend.config.AppProperties;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 负责用户自定义头像的格式魔数校验、有界安全存储与文件资源加载。
 */
@Component
public class AvatarFiles {

    /** 单张头像文件允许的最大字节数（2 MB）。 */
    static final long MAX_AVATAR_BYTES = 2L * 1024L * 1024L;

    private static final Pattern SAFE_KEY = Pattern.compile("^[a-f0-9]{64}\\.(png|jpg|webp)$");
    private final Path avatarsRoot;
    private final JdbcTemplate db;

    /** 初始化本地头像存储目录（默认位于 {@code {dataRoot}/raw/avatars}）。 */
    public AvatarFiles(AppProperties properties, JdbcTemplate db) {
        this.avatarsRoot = Paths.get(properties.getStorage().getDataRoot())
                .resolve("raw")
                .resolve("avatars")
                .toAbsolutePath()
                .normalize();
        this.db = db;
    }

    /**
     * 校验上传图片的魔数与字节上限并按内容 SHA-256 摘要落盘，返回安全存储 key。
     */
    String save(MultipartFile file) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("请选择要上传的头像图片。");
        }
        if (file.getSize() > MAX_AVATAR_BYTES) {
            throw new IllegalArgumentException("头像文件大小不能超过 2 MB。");
        }
        byte[] bytes = file.getBytes();
        if (bytes.length == 0 || bytes.length > MAX_AVATAR_BYTES) {
            throw new IllegalArgumentException("头像文件大小无效或超过 2 MB 上限。");
        }
        String ext = detectExtension(bytes);
        if (ext == null) {
            throw new IllegalArgumentException("仅支持 PNG、JPEG 或 WEBP 格式的真实图片文件。");
        }

        String digest = sha256Hex(bytes);
        String key = digest + ext;
        Files.createDirectories(avatarsRoot);
        Path target = resolveSafe(key);
        if (!Files.exists(target)) {
            Files.write(target, bytes);
        }
        return key;
    }

    /** 加载已存储的用户自定义头像文件资源；key 非法或文件缺失时返回 {@code null}。 */
    public LoadedAvatar load(String key) {
        if (key == null || !SAFE_KEY.matcher(key).matches()) {
            return null;
        }
        Path target = resolveSafe(key);
        if (!Files.isRegularFile(target)) {
            return null;
        }
        return new LoadedAvatar(new FileSystemResource(target), mediaTypeForKey(key), key);
    }

    /** 当旧的自定义头像不再被任何账号引用时安全删除本地文件。 */
    void deleteIfUnused(String oldKey) {
        if (oldKey == null || !SAFE_KEY.matcher(oldKey).matches()) {
            return;
        }
        Integer refs = db.queryForObject("SELECT COUNT(*) FROM app_user WHERE avatar_key = ?", Integer.class, oldKey);
        if (refs != null && refs > 0) {
            return;
        }
        try {
            Files.deleteIfExists(resolveSafe(oldKey));
        } catch (IOException ignored) {
            // 清理失败不影响主资料修改流程
        }
    }

    /** 校验文件头魔数，防止脚本或 HTML 伪装为头像图片。 */
    static String detectExtension(byte[] bytes) {
        if (bytes.length >= 8
                && (bytes[0] & 0xFF) == 0x89 && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G'
                && bytes[4] == '\r' && bytes[5] == '\n' && bytes[6] == 0x1A && bytes[7] == '\n') {
            return ".png";
        }
        if (bytes.length >= 3
                && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8 && (bytes[2] & 0xFF) == 0xFF) {
            return ".jpg";
        }
        if (bytes.length >= 12
                && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P') {
            return ".webp";
        }
        return null;
    }

    /** 解析并验证安全存储路径，杜绝目录穿越。 */
    private Path resolveSafe(String key) {
        Path resolved = avatarsRoot.resolve(key).normalize();
        if (!resolved.startsWith(avatarsRoot)) {
            throw new IllegalArgumentException("头像路径非法。");
        }
        return resolved;
    }

    /** 根据文件扩展名返回准确的静态图片媒体类型。 */
    private static MediaType mediaTypeForKey(String key) {
        String lower = key.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".jpg")) return MediaType.IMAGE_JPEG;
        if (lower.endsWith(".webp")) return MediaType.parseMediaType("image/webp");
        return MediaType.IMAGE_PNG;
    }

    /** 计算上传字节流的 SHA-256 十六进制摘要。 */
    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("系统缺少 SHA-256 算法支持", ex);
        }
    }

    /** 已加载的可流式输出头像资源封装。 */
    public record LoadedAvatar(FileSystemResource resource, MediaType mediaType, String filename) {
    }
}

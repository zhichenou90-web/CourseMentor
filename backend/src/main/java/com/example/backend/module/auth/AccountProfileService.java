package com.example.backend.module.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.Objects;
import java.util.Set;

/**
 * 处理当前登录用户的个人资料更新、头像管理、学习偏好配置、邮箱绑定与密码修改业务。
 */
@Service
class AccountProfileService {

    /** 合法学习目标枚举白名单。 */
    static final Set<String> ALLOWED_GOALS = Set.of("COURSE_STUDY", "EXAM_408", "INTERVIEW", "PROJECT");

    /** 合法 AI 伴学讲解风格枚举白名单。 */
    static final Set<String> ALLOWED_STYLES = Set.of("BALANCED", "INTUITIVE", "RIGOROUS", "CONCISE");

    /** 合法内置极简预设头像白名单。 */
    static final Set<String> ALLOWED_PRESETS = Set.of(
            "preset:slate", "preset:teal", "preset:indigo",
            "preset:moss", "preset:amber", "preset:plum"
    );

    private final AccountMapper accounts;
    private final AvatarFiles avatars;
    private final JdbcTemplate db;
    private final TransactionTemplate transactions;
    private final PasswordEncoder passwords;
    private final AuthSessions sessions;

    /** 注入账号查询、头像文件存储、数据库事务及密码编码依赖。 */
    AccountProfileService(
            AccountMapper accounts,
            AvatarFiles avatars,
            JdbcTemplate db,
            TransactionTemplate transactions,
            PasswordEncoder passwords,
            AuthSessions sessions
    ) {
        this.accounts = accounts;
        this.avatars = avatars;
        this.db = db;
        this.transactions = transactions;
        this.passwords = passwords;
        this.sessions = sessions;
    }

    /** 查询本人最新完整资料。 */
    UserView currentProfile(long userId) {
        UserView view = accounts.findActiveProfileById(userId);
        if (view == null) {
            throw error(HttpStatus.UNAUTHORIZED, "ACCOUNT_UNAVAILABLE", "当前账号会话已失效，请重新登录。");
        }
        return view;
    }

    /**
     * 更新当前用户的昵称、简介、内置预设头像及个性化学习偏好。
     */
    UserView updateProfile(
            long userId,
            String displayName,
            String bio,
            String avatarPreset,
            String learningGoal,
            Integer dailyTargetMinutes,
            String aiAnswerStyle
    ) {
        AccountMapper.ProfileRow existing = accounts.findActiveProfileRowById(userId);
        if (existing == null) {
            throw error(HttpStatus.UNAUTHORIZED, "ACCOUNT_UNAVAILABLE", "当前账号已停用或不存在。");
        }

        String nextName = existing.displayName();
        if (displayName != null) {
            String trimmed = EmailAccountService.sanitizeDisplayText(displayName);
            if (trimmed.isEmpty() || trimmed.length() > 32) {
                throw error(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_DISPLAY_NAME", "昵称须为 1 至 32 个有效可见字符。");
            }
            nextName = trimmed;
        }

        String nextBio = existing.bio();
        if (bio != null) {
            String trimmedBio = bio.replaceAll("[\\p{Cf}\\p{Cc}&&[^\\n]]", "").strip();
            if (trimmedBio.length() > 200) {
                throw error(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_BIO", "个人简介不能超过 200 个字符。");
            }
            nextBio = trimmedBio.isEmpty() ? null : trimmedBio;
        }

        String oldAvatarKey = existing.avatarKey();
        String nextAvatarKey = oldAvatarKey;
        if (avatarPreset != null) {
            String cleanPreset = avatarPreset.strip();
            if (cleanPreset.isEmpty()) {
                nextAvatarKey = null;
            } else {
                if (!ALLOWED_PRESETS.contains(cleanPreset)) {
                    throw error(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_AVATAR_PRESET", "所选预设头像不受支持。");
                }
                nextAvatarKey = cleanPreset;
            }
        }

        String nextGoal = existing.learningGoal();
        if (learningGoal != null) {
            String cleanGoal = learningGoal.strip();
            if (!ALLOWED_GOALS.contains(cleanGoal)) {
                throw error(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_LEARNING_GOAL", "所选学习目标不受支持。");
            }
            nextGoal = cleanGoal;
        }

        int nextMinutes = existing.dailyTargetMinutes();
        if (dailyTargetMinutes != null) {
            if (dailyTargetMinutes < 15 || dailyTargetMinutes > 240) {
                throw error(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_DAILY_MINUTES", "每日学习目标时长须在 15 至 240 分钟之间。");
            }
            nextMinutes = dailyTargetMinutes;
        }

        String nextStyle = existing.aiAnswerStyle();
        if (aiAnswerStyle != null) {
            String cleanStyle = aiAnswerStyle.strip();
            if (!ALLOWED_STYLES.contains(cleanStyle)) {
                throw error(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_AI_STYLE", "所选 AI 讲解风格不受支持。");
            }
            nextStyle = cleanStyle;
        }

        accounts.updateProfile(userId, nextName, nextBio, nextAvatarKey, nextGoal, nextMinutes, nextStyle);
        if (!Objects.equals(oldAvatarKey, nextAvatarKey)) {
            avatars.deleteIfUnused(oldAvatarKey);
        }
        return currentProfile(userId);
    }

    /** 校验并保存本人上传的自定义头像图片，同时清理不再被引用的旧头像文件。 */
    UserView uploadAvatar(long userId, MultipartFile file) {
        String newKey;
        try {
            newKey = avatars.save(file);
        } catch (IllegalArgumentException ex) {
            throw error(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_AVATAR_FILE", ex.getMessage());
        } catch (IOException ex) {
            throw error(HttpStatus.INTERNAL_SERVER_ERROR, "AVATAR_STORAGE_FAILED", "头像写入失败，请稍后重试。");
        }

        String oldKey = accounts.findAvatarKey(userId);
        int updated = accounts.updateAvatarKey(userId, newKey);
        if (updated != 1) {
            avatars.deleteIfUnused(newKey);
            throw error(HttpStatus.CONFLICT, "ACCOUNT_UNAVAILABLE", "当前账号不可用，未能保存头像。");
        }
        if (!Objects.equals(oldKey, newKey)) {
            avatars.deleteIfUnused(oldKey);
        }
        return currentProfile(userId);
    }

    /** 清除当前用户头像设置并回收旧文件，恢复默认首字展示。 */
    UserView removeAvatar(long userId) {
        String oldKey = accounts.findAvatarKey(userId);
        accounts.updateAvatarKey(userId, null);
        avatars.deleteIfUnused(oldKey);
        return currentProfile(userId);
    }

    /** 加载当前用户自己上传的自定义头像资源（无上传头像或使用预设时返回 null）。 */
    AvatarFiles.LoadedAvatar loadOwnAvatar(long userId) {
        String key = accounts.findAvatarKey(userId);
        return avatars.load(key);
    }

    /**
     * 核对原密码与新密码规则后更新密码摘要并递增会话版本，使其他设备旧会话失效并保持当前会话有效。
     */
    void changePassword(
            long userId,
            String currentPassword,
            String newPassword,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        EmailAccountService.validatePasswordPolicy(newPassword);
        AccountMapper.LoginRow latest = transactions.execute(status -> {
            var row = accounts.loginById(userId);
            if (row == null || !"ACTIVE".equals(row.accountStatus())) {
                throw error(HttpStatus.UNAUTHORIZED, "ACCOUNT_UNAVAILABLE", "当前账号不可用。");
            }
            if (currentPassword == null || !passwords.matches(currentPassword, row.passwordHash())) {
                throw error(HttpStatus.UNPROCESSABLE_ENTITY, "CURRENT_PASSWORD_INCORRECT", "当前登录密码不正确，请核对后重试。");
            }
            if (passwords.matches(newPassword, row.passwordHash())) {
                throw error(HttpStatus.UNPROCESSABLE_ENTITY, "PASSWORD_UNCHANGED", "新密码不能与当前密码相同。");
            }
            db.update("""
                    UPDATE app_user
                    SET password_hash = ?, session_version = session_version + 1, updated_at = UTC_TIMESTAMP(3)
                    WHERE id = ? AND account_status = 'ACTIVE'
                    """, passwords.encode(newPassword), userId);
            return accounts.loginById(userId);
        });
        if (latest != null) {
            sessions.refreshCurrentPrincipal(latest, request, response);
        }
    }

    /** 构造带有明确 HTTP 状态码与错误标识的账号流程异常。 */
    private static EmailAccountService.AccountError error(HttpStatus status, String code, String message) {
        return new EmailAccountService.AccountError(status, code, message);
    }
}

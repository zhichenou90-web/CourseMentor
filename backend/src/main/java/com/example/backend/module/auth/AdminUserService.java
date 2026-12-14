package com.example.backend.module.auth;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 为管理员后台提供平台账号分页检索、状态管理（启用/停用学生账号）与学生头像受权查看服务。
 */
@Service
class AdminUserService {

    private static final Set<String> ALLOWED_ROLES = Set.of("STUDENT", "ADMIN");
    private static final Set<String> ALLOWED_STATUSES = Set.of("ACTIVE", "DISABLED");

    private final JdbcTemplate db;
    private final AvatarFiles avatars;

    /** 注入数据库查询与头像存储组件。 */
    AdminUserService(JdbcTemplate db, AvatarFiles avatars) {
        this.db = db;
        this.avatars = avatars;
    }

    /** 返回给管理端的脱敏账号摘要行（严禁包含密码摘要）。 */
    record AdminUserItem(
            String userId,
            String loginName,
            String displayName,
            String role,
            String email,
            boolean emailVerified,
            String accountStatus,
            String avatarUrl,
            String avatarPreset,
            String bio,
            String learningGoal,
            int dailyTargetMinutes,
            String aiAnswerStyle,
            Instant createdAt,
            Instant updatedAt
    ) {
    }

    /** 分页返回结果载体。 */
    record AdminUserPage(List<AdminUserItem> items, long total, int page, int size) {
    }

    /** 按关键词、角色与状态分页查询平台用户列表。 */
    AdminUserPage list(String keyword, String role, String status, int page, int size) {
        if (page < 1 || size < 1 || size > 100) {
            throw new EmailAccountService.AccountError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_FILTER", "页码须大于等于 1，每页条数须在 1 至 100 之间。");
        }
        int safePage = page;
        int safeSize = Math.min(50, size);
        int offset = (safePage - 1) * safeSize;

        var where = new StringBuilder(" WHERE 1=1 ");
        var params = new ArrayList<Object>();
        if (keyword != null && !keyword.isBlank()) {
            String like = "%" + keyword.strip() + "%";
            where.append(" AND (login_name LIKE ? OR display_name LIKE ? OR COALESCE(email, '') LIKE ?) ");
            params.add(like);
            params.add(like);
            params.add(like);
        }
        if (role != null && !role.isBlank()) {
            String cleanRole = role.strip().toUpperCase();
            if (!ALLOWED_ROLES.contains(cleanRole)) {
                throw new EmailAccountService.AccountError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_ROLE", "筛选角色参数无效。");
            }
            where.append(" AND role = ? ");
            params.add(cleanRole);
        }
        if (status != null && !status.isBlank()) {
            String cleanStatus = status.strip().toUpperCase();
            if (!ALLOWED_STATUSES.contains(cleanStatus)) {
                throw new EmailAccountService.AccountError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_STATUS", "筛选状态参数无效。");
            }
            where.append(" AND account_status = ? ");
            params.add(cleanStatus);
        }

        Long total = db.queryForObject("SELECT COUNT(*) FROM app_user" + where, Long.class, params.toArray());
        var listParams = new ArrayList<Object>(params);
        listParams.add(safeSize);
        listParams.add(offset);

        List<AdminUserItem> items = db.query("""
                SELECT id, login_name, display_name, role, email, (email_verified_at IS NOT NULL) AS email_verified,
                       account_status, avatar_key, bio, learning_goal, daily_target_minutes, ai_answer_style,
                       created_at, updated_at
                FROM app_user
                """ + where + " ORDER BY CASE WHEN role = 'ADMIN' THEN 0 ELSE 1 END, id DESC LIMIT ? OFFSET ?",
                (rs, rowNum) -> mapItem(rs),
                listParams.toArray());

        return new AdminUserPage(items, total == null ? 0L : total, safePage, safeSize);
    }

    /**
     * 更新学生账号启用/停用状态，停用时同步递增 {@code session_version} 使在线会话立即下线；禁止操作管理员账号。
     */
    AdminUserItem updateStatus(long actorAdminId, long targetUserId, String accountStatus) {
        String cleanStatus = accountStatus == null ? "" : accountStatus.strip().toUpperCase();
        if (!ALLOWED_STATUSES.contains(cleanStatus)) {
            throw new EmailAccountService.AccountError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_STATUS", "目标账号状态仅支持 ACTIVE 或 DISABLED。");
        }
        if (actorAdminId == targetUserId) {
            throw new EmailAccountService.AccountError(HttpStatus.CONFLICT, "ADMIN_ACCOUNT_PROTECTED", "不能更改当前登录管理员自身的状态。");
        }
        List<String> roles = db.query("SELECT role FROM app_user WHERE id = ?", (rs, n) -> rs.getString(1), targetUserId);
        if (roles.isEmpty()) {
            throw new EmailAccountService.AccountError(HttpStatus.NOT_FOUND, "USER_NOT_FOUND", "目标用户不存在。");
        }
        if (!"STUDENT".equals(roles.get(0))) {
            throw new EmailAccountService.AccountError(HttpStatus.CONFLICT, "ADMIN_ACCOUNT_PROTECTED", "管理端仅允许启停学生账号，管理员账号受保护。");
        }

        db.update("""
                UPDATE app_user
                SET account_status = ?,
                    session_version = CASE WHEN ? = 'DISABLED' THEN session_version + 1 ELSE session_version END,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND role = 'STUDENT'
                """, cleanStatus, cleanStatus, targetUserId);

        return findOne(targetUserId);
    }

    /** 供管理员在用户列表内受权读取指定账号已上传的头像图片。 */
    AvatarFiles.LoadedAvatar loadUserAvatar(long targetUserId) {
        List<String> keys = db.query("SELECT avatar_key FROM app_user WHERE id = ?", (rs, n) -> rs.getString(1), targetUserId);
        if (keys.isEmpty()) {
            return null;
        }
        return avatars.load(keys.get(0));
    }

    /** 按主键加载单条管理端用户摘要视图。 */
    private AdminUserItem findOne(long userId) {
        List<AdminUserItem> items = db.query("""
                SELECT id, login_name, display_name, role, email, (email_verified_at IS NOT NULL) AS email_verified,
                       account_status, avatar_key, bio, learning_goal, daily_target_minutes, ai_answer_style,
                       created_at, updated_at
                FROM app_user WHERE id = ?
                """, (rs, rowNum) -> mapItem(rs), userId);
        if (items.isEmpty()) {
            throw new EmailAccountService.AccountError(HttpStatus.NOT_FOUND, "USER_NOT_FOUND", "目标用户不存在。");
        }
        return items.get(0);
    }

    /** 将数据库行映射为脱敏的 {@link AdminUserItem}。 */
    private static AdminUserItem mapItem(java.sql.ResultSet rs) throws java.sql.SQLException {
        long id = rs.getLong("id");
        String avatarKey = rs.getString("avatar_key");
        String preset = (avatarKey != null && avatarKey.startsWith(AccountMapper.PRESET_PREFIX)) ? avatarKey : null;
        String url = null;
        if (avatarKey != null && !avatarKey.isBlank() && preset == null) {
            int dot = avatarKey.indexOf('.');
            String ver = dot > 8 ? avatarKey.substring(0, 12) : Integer.toHexString(avatarKey.hashCode());
            url = "/api/v1/admin/users/" + id + "/avatar?v=" + ver;
        }
        LocalDateTime created = rs.getObject("created_at", LocalDateTime.class);
        LocalDateTime updated = rs.getObject("updated_at", LocalDateTime.class);
        return new AdminUserItem(
                Long.toString(id),
                rs.getString("login_name"),
                rs.getString("display_name"),
                rs.getString("role"),
                rs.getString("email"),
                rs.getBoolean("email_verified"),
                rs.getString("account_status"),
                url,
                preset,
                rs.getString("bio"),
                rs.getString("learning_goal"),
                rs.getInt("daily_target_minutes"),
                rs.getString("ai_answer_style"),
                created == null ? null : created.toInstant(ZoneOffset.UTC),
                updated == null ? null : updated.toInstant(ZoneOffset.UTC)
        );
    }
}

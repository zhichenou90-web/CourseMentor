package com.example.backend.module.auth;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.time.ZoneOffset;

/**
 * 提供账号认证、会话复核、个人资料读取与修改所需的数据库查询。
 */
@Mapper
public interface AccountMapper {

    /**
     * 预设头像标识符统一前缀。
     */
    String PRESET_PREFIX = "preset:";

    /**
     * 保存参与密码认证、验证码登录及会话版本核对的账号字段。
     */
    record LoginRow(long id, String role, String accountStatus, String passwordHash, long sessionVersion) {
    }

    /**
     * 映射数据库表 {@code app_user} 完整可见资料行的内部投影。
     */
    record ProfileRow(
            long id,
            String loginName,
            String displayName,
            String role,
            String email,
            boolean emailVerified,
            String avatarKey,
            String bio,
            String learningGoal,
            int dailyTargetMinutes,
            String aiAnswerStyle,
            LocalDateTime createdAt
    ) {
        /** 将数据库记录投影转换为对外可安全返回的 {@link UserView}。 */
        UserView toUserView() {
            String preset = (avatarKey != null && avatarKey.startsWith(PRESET_PREFIX)) ? avatarKey : null;
            String url = null;
            if (avatarKey != null && !avatarKey.isBlank() && preset == null) {
                int dot = avatarKey.indexOf('.');
                String ver = dot > 8 ? avatarKey.substring(0, 12) : Integer.toHexString(avatarKey.hashCode());
                url = "/api/v1/account/avatar?v=" + ver;
            }
            return new UserView(
                    Long.toString(id),
                    loginName,
                    displayName,
                    role,
                    email,
                    emailVerified,
                    url,
                    preset,
                    bio,
                    learningGoal != null ? learningGoal : "COURSE_STUDY",
                    dailyTargetMinutes > 0 ? dailyTargetMinutes : 45,
                    aiAnswerStyle != null ? aiAnswerStyle : "BALANCED",
                    createdAt != null ? createdAt.toInstant(ZoneOffset.UTC) : null
            );
        }
    }

    /**
     * 仅供 AI 伴学或学习计划内部拼装上下文使用的非隐私学习偏好字段。
     */
    record LearningPreferenceRow(String learningGoal, int dailyTargetMinutes, String aiAnswerStyle) {
    }

    /** 按平台账号名查询用于密码认证的信息。 */
    @Select("""
            SELECT id, role, account_status, password_hash, session_version
            FROM app_user WHERE login_name = #{loginName}
            """)
    LoginRow loginRow(String loginName);

    /** 按已验证邮箱查询用于密码或验证码登录认证的信息。 */
    @Select("""
            SELECT id, role, account_status, password_hash, session_version
            FROM app_user WHERE email = #{email} AND email_verified_at IS NOT NULL
            """)
    LoginRow loginByEmail(String email);

    /** 按主键 ID 查询当前仍处于启用状态的认证字段（禁用本地一级缓存，确保改密后读取最新 {@code session_version}）。 */
    @Options(flushCache = Options.FlushCachePolicy.TRUE)
    @Select("""
            SELECT id, role, account_status, password_hash, session_version
            FROM app_user WHERE id = #{id}
            """)
    LoginRow loginById(long id);

    /** 按账号和会话版本查询当前仍可访问的数据库资料投影。 */
    @Options(flushCache = Options.FlushCachePolicy.TRUE)
    @Select("""
            SELECT id,
                   login_name,
                   display_name,
                   role,
                   email,
                   (email_verified_at IS NOT NULL) AS email_verified,
                   avatar_key,
                   bio,
                   learning_goal,
                   daily_target_minutes,
                   ai_answer_style,
                   created_at
            FROM app_user
            WHERE id = #{id}
              AND session_version = #{sessionVersion}
              AND account_status = 'ACTIVE'
              AND role IN ('ADMIN', 'STUDENT')
            """)
    ProfileRow activeProfileRow(long id, long sessionVersion);

    /** 按账号和会话版本查询当前仍可访问的完整用户视图。 */
    default UserView activeProfile(long id, long sessionVersion) {
        ProfileRow row = activeProfileRow(id, sessionVersion);
        return row == null ? null : row.toUserView();
    }

    /** 按用户主键查询最新可见用户资料（不校验会话版本，供本人刚更新资料或改密后读取）。 */
    @Options(flushCache = Options.FlushCachePolicy.TRUE)
    @Select("""
            SELECT id,
                   login_name,
                   display_name,
                   role,
                   email,
                   (email_verified_at IS NOT NULL) AS email_verified,
                   avatar_key,
                   bio,
                   learning_goal,
                   daily_target_minutes,
                   ai_answer_style,
                   created_at
            FROM app_user
            WHERE id = #{id} AND account_status = 'ACTIVE'
            """)
    ProfileRow findActiveProfileRowById(long id);

    /** 按用户主键查询最新 {@link UserView}。 */
    default UserView findActiveProfileById(long id) {
        ProfileRow row = findActiveProfileRowById(id);
        return row == null ? null : row.toUserView();
    }

    /** 查询指定用户当前存储的 {@code avatar_key}。 */
    @Select("SELECT avatar_key FROM app_user WHERE id = #{id}")
    String findAvatarKey(long id);

    /** 查询当前用户的学习目标与 AI 回答风格偏好。 */
    @Select("""
            SELECT learning_goal, daily_target_minutes, ai_answer_style
            FROM app_user
            WHERE id = #{id}
            """)
    LearningPreferenceRow findLearningPreference(long id);

    /** 更新用户昵称、简介、学习偏好与可选预设头像标识。 */
    @Update("""
            UPDATE app_user
            SET display_name = #{displayName},
                bio = #{bio},
                avatar_key = #{avatarKey},
                learning_goal = #{learningGoal},
                daily_target_minutes = #{dailyTargetMinutes},
                ai_answer_style = #{aiAnswerStyle},
                updated_at = UTC_TIMESTAMP(3)
            WHERE id = #{id} AND account_status = 'ACTIVE'
            """)
    int updateProfile(long id, String displayName, String bio, String avatarKey,
                      String learningGoal, int dailyTargetMinutes, String aiAnswerStyle);

    /** 仅更新用户头像标识（本地文件 key 或 null）。 */
    @Update("""
            UPDATE app_user
            SET avatar_key = #{avatarKey}, updated_at = UTC_TIMESTAMP(3)
            WHERE id = #{id} AND account_status = 'ACTIVE'
            """)
    int updateAvatarKey(long id, String avatarKey);
}

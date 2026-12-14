package com.example.backend.module.auth;

import java.time.Instant;

/**
 * 登录成功或查询当前会话时返回的完整当前用户资料（不含敏感凭证）。
 */
public record UserView(
        String userId,
        String loginName,
        String displayName,
        String role,
        String email,
        boolean emailVerified,
        String avatarUrl,
        String avatarPreset,
        String bio,
        String learningGoal,
        int dailyTargetMinutes,
        String aiAnswerStyle,
        Instant createdAt
) {
}

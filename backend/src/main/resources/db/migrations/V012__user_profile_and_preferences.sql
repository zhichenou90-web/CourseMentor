-- V012: 为 app_user 新增用户头像、个人简介与个性化学习偏好字段

ALTER TABLE `app_user`
  ADD COLUMN `avatar_key` VARCHAR(255) NULL COMMENT '本地上传头像文件名或内置预设标识 preset:*' AFTER `display_name`,
  ADD COLUMN `bio` VARCHAR(200) NULL COMMENT '个人简介或学习宣言' AFTER `avatar_key`,
  ADD COLUMN `learning_goal` VARCHAR(32) NOT NULL DEFAULT 'COURSE_STUDY' COMMENT 'COURSE_STUDY / EXAM_408 / INTERVIEW / PROJECT' AFTER `bio`,
  ADD COLUMN `daily_target_minutes` INT NOT NULL DEFAULT 45 COMMENT '每日学习目标分钟数（15~240）' AFTER `learning_goal`,
  ADD COLUMN `ai_answer_style` VARCHAR(32) NOT NULL DEFAULT 'BALANCED' COMMENT 'BALANCED / INTUITIVE / RIGOROUS / CONCISE' AFTER `daily_target_minutes`;

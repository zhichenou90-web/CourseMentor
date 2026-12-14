-- CourseMentor 首版数据库建表脚本（MySQL 8.0.46 / InnoDB / utf8mb4）
-- 依据：docs/07-数据库设计.md（仅包含结构定义，不包含演示课程种子数据）

CREATE DATABASE IF NOT EXISTS `course_mentor`
  DEFAULT CHARACTER SET utf8mb4
  DEFAULT COLLATE utf8mb4_0900_ai_ci;

USE `course_mentor`;

-- ============================================================
-- 1. 账号与课程目录
-- ============================================================

CREATE TABLE IF NOT EXISTS `app_user` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `login_name` VARCHAR(64) NOT NULL,
  `email` VARCHAR(254) CHARACTER SET ascii COLLATE ascii_bin NULL,
  `email_verified_at` DATETIME(3) NULL,
  `display_name` VARCHAR(64) NOT NULL,
  `avatar_key` VARCHAR(255) NULL COMMENT '本地上传头像文件名或内置预设标识 preset:*',
  `bio` VARCHAR(200) NULL COMMENT '个人简介或学习宣言',
  `learning_goal` VARCHAR(32) NOT NULL DEFAULT 'COURSE_STUDY' COMMENT 'COURSE_STUDY / EXAM_408 / INTERVIEW / PROJECT',
  `daily_target_minutes` INT NOT NULL DEFAULT 45 COMMENT '每日学习目标分钟数（15~240）',
  `ai_answer_style` VARCHAR(32) NOT NULL DEFAULT 'BALANCED' COMMENT 'BALANCED / INTUITIVE / RIGOROUS / CONCISE',
  `role` VARCHAR(16) NOT NULL COMMENT 'ADMIN / STUDENT',
  `account_status` VARCHAR(16) NOT NULL DEFAULT 'ACTIVE' COMMENT 'ACTIVE / DISABLED',
  `password_hash` VARCHAR(255) NOT NULL,
  `session_version` BIGINT NOT NULL DEFAULT 0,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_app_user_login_name` (`login_name`),
  UNIQUE KEY `uk_app_user_email` (`email`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `email_verification` (
  `email` VARCHAR(254) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `purpose` VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `challenge_id` CHAR(36) CHARACTER SET ascii NOT NULL,
  `session_digest` CHAR(64) CHARACTER SET ascii NOT NULL,
  `code_digest` CHAR(64) CHARACTER SET ascii NULL,
  `attempts` INT NOT NULL DEFAULT 0,
  `sent_at` DATETIME(3) NOT NULL,
  `expires_at` DATETIME(3) NOT NULL,
  PRIMARY KEY (`email`, `purpose`),
  KEY `idx_email_verification_expiry` (`expires_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `email_send_quota` (
  `scope` VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `subject_digest` CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `window_start` DATETIME NOT NULL,
  `requests` INT NOT NULL DEFAULT 0,
  PRIMARY KEY (`scope`, `subject_digest`, `window_start`),
  KEY `idx_email_quota_window` (`window_start`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `course` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `course_code` VARCHAR(64) NOT NULL,
  `title` VARCHAR(128) NOT NULL,
  `description` TEXT NULL,
  `status` VARCHAR(16) NOT NULL DEFAULT 'DRAFT' COMMENT 'DRAFT / PUBLISHED / UNPUBLISHED',
  `revision` INT NOT NULL DEFAULT 1,
  `published_at` DATETIME(3) NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_course_code` (`course_code`),
  KEY `idx_course_status_id` (`status`, `id`),
  CONSTRAINT `ck_course_status` CHECK (`status` IN ('DRAFT', 'PUBLISHED', 'UNPUBLISHED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `chapter` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `course_id` BIGINT NOT NULL,
  `title` VARCHAR(128) NOT NULL,
  `sort_order` INT NOT NULL DEFAULT 0,
  `status` VARCHAR(16) NOT NULL DEFAULT 'ACTIVE' COMMENT 'ACTIVE / DISABLED',
  `revision` INT NOT NULL DEFAULT 1,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_chapter_course_id` (`course_id`, `id`),
  UNIQUE KEY `uk_chapter_course_title` (`course_id`, `title`),
  KEY `idx_chapter_nav` (`course_id`, `status`, `sort_order`, `id`),
  CONSTRAINT `fk_chapter_course`
    FOREIGN KEY (`course_id`) REFERENCES `course` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `knowledge_point` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `course_id` BIGINT NOT NULL,
  `chapter_id` BIGINT NOT NULL,
  `title` VARCHAR(128) NOT NULL,
  `sort_order` INT NOT NULL DEFAULT 0,
  `status` VARCHAR(16) NOT NULL DEFAULT 'ACTIVE' COMMENT 'ACTIVE / DISABLED',
  `revision` INT NOT NULL DEFAULT 1,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_kp_course_chapter_id` (`course_id`, `chapter_id`, `id`),
  UNIQUE KEY `uk_kp_course_id` (`course_id`, `id`),
  UNIQUE KEY `uk_kp_chapter_title` (`course_id`, `chapter_id`, `title`),
  KEY `idx_kp_nav` (`course_id`, `chapter_id`, `status`, `sort_order`, `id`),
  CONSTRAINT `fk_kp_chapter`
    FOREIGN KEY (`course_id`, `chapter_id`) REFERENCES `chapter` (`course_id`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- ============================================================
-- 2. 教学资料、版本、知识切片与后台解析任务
-- ============================================================

CREATE TABLE IF NOT EXISTS `course_document` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `course_id` BIGINT NOT NULL,
  `chapter_id` BIGINT NULL,
  `current_version_id` BIGINT NULL,
  `availability_status` VARCHAR(16) NOT NULL DEFAULT 'ACTIVE' COMMENT '库内启用标记 ACTIVE / OFFLINE，接口按 current_version_id 映射为 UNPUBLISHED / PUBLISHED / DISABLED',
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_doc_course_id` (`course_id`, `id`),
  KEY `idx_doc_course_status` (`course_id`, `availability_status`, `id`),
  KEY `idx_doc_chapter` (`course_id`, `chapter_id`),
  KEY `idx_doc_current_ver` (`course_id`, `id`, `current_version_id`),
  CONSTRAINT `fk_doc_course`
    FOREIGN KEY (`course_id`) REFERENCES `course` (`id`),
  CONSTRAINT `fk_doc_chapter`
    FOREIGN KEY (`course_id`, `chapter_id`) REFERENCES `chapter` (`course_id`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `document_version` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `course_id` BIGINT NOT NULL,
  `document_id` BIGINT NOT NULL,
  `version_no` INT NOT NULL,
  `revision` INT NOT NULL DEFAULT 1,
  `title` VARCHAR(255) NOT NULL,
  `original_file_key` VARCHAR(512) NOT NULL,
  `source_format` VARCHAR(16) NOT NULL DEFAULT 'PDF',
  `parsed_file_key` VARCHAR(512) NULL,
  `preview_file_key` VARCHAR(512) NULL,
  `markdown_file_key` VARCHAR(512) NULL,
  `ingest_page_from` INT NULL,
  `ingest_page_to` INT NULL,
  `auto_publish_on_index_ready` TINYINT(1) NOT NULL DEFAULT 0,
  `source_note` VARCHAR(512) NOT NULL,
  `license_note` VARCHAR(512) NOT NULL,
  `legacy_allowed_scope` VARCHAR(32) NULL COMMENT '旧版授权说明，仅供人工核对',
  `local_demo_use` BIT(1) NOT NULL DEFAULT b'0',
  `student_preview_allowed` BIT(1) NOT NULL DEFAULT b'0',
  `external_text_processing_allowed` BIT(1) NOT NULL DEFAULT b'0',
  `external_image_processing_allowed` BIT(1) NOT NULL DEFAULT b'0',
  `review_status` VARCHAR(32) NOT NULL DEFAULT 'DRAFT' COMMENT 'DRAFT / PENDING_REVIEW / APPROVED / RETURNED',
  `review_note` TEXT NULL,
  `index_status` VARCHAR(32) NOT NULL DEFAULT 'NOT_READY' COMMENT 'NOT_READY / BUILDING / READY / FAILED',
  `indexed_at` DATETIME(3) NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_doc_ver_no` (`course_id`, `document_id`, `version_no`),
  UNIQUE KEY `uk_doc_ver_doc_id` (`course_id`, `document_id`, `id`),
  UNIQUE KEY `uk_doc_ver_course_id` (`course_id`, `id`),
  CONSTRAINT `fk_doc_ver_document`
    FOREIGN KEY (`course_id`, `document_id`) REFERENCES `course_document` (`course_id`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `document_asset` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `course_id` BIGINT NOT NULL,
  `document_version_id` BIGINT NOT NULL,
  `asset_key` VARCHAR(64) NOT NULL,
  `asset_type` VARCHAR(24) NOT NULL DEFAULT 'FIGURE' COMMENT 'FIGURE / TABLE_SNAP',
  `pdf_page` INT NOT NULL,
  `bbox_json` JSON NULL,
  `file_key` VARCHAR(512) NOT NULL,
  `caption_text` VARCHAR(512) NULL,
  `extract_source` VARCHAR(24) NOT NULL DEFAULT 'EMBEDDED' COMMENT 'DOCMIND / EMBEDDED / VECTOR_CROP / MANUAL',
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_doc_asset_ver_id` (`course_id`, `document_version_id`, `id`),
  UNIQUE KEY `uk_doc_asset_ver_key` (`course_id`, `document_version_id`, `asset_key`),
  KEY `idx_doc_asset_page` (`course_id`, `document_version_id`, `pdf_page`),
  CONSTRAINT `fk_doc_asset_ver`
    FOREIGN KEY (`course_id`, `document_version_id`) REFERENCES `document_version` (`course_id`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `knowledge_chunk` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `course_id` BIGINT NOT NULL,
  `document_version_id` BIGINT NOT NULL,
  `chapter_id` BIGINT NULL,
  `knowledge_point_id` BIGINT NULL,
  `asset_id` BIGINT NULL,
  `chunk_no` INT NOT NULL,
  `title` VARCHAR(180) NULL,
  `kind` VARCHAR(16) NOT NULL DEFAULT 'TEXT',
  `origin_key` VARCHAR(40) NULL,
  `revision` INT NOT NULL DEFAULT 1,
  `content` MEDIUMTEXT NOT NULL,
  `pdf_page_from` INT NOT NULL,
  `pdf_page_to` INT NOT NULL,
  `printed_page_label` VARCHAR(32) NULL,
  `quality_status` VARCHAR(16) NOT NULL DEFAULT 'PASS' COMMENT 'PASS / WARNING / ERROR',
  `quality_flags_json` JSON NULL,
  `auto_classified` TINYINT(1) NOT NULL DEFAULT 0,
  `review_status` VARCHAR(32) NOT NULL DEFAULT 'PENDING_REVIEW',
  `review_note` VARCHAR(512) NULL,
  `is_enabled` TINYINT(1) NOT NULL DEFAULT 1,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_chunk_ver_no` (`course_id`, `document_version_id`, `chunk_no`),
  UNIQUE KEY `uk_chunk_origin` (`course_id`, `document_version_id`, `origin_key`),
  UNIQUE KEY `uk_chunk_ver_id` (`course_id`, `document_version_id`, `id`),
  KEY `idx_chunk_ver_enabled` (`course_id`, `document_version_id`, `is_enabled`, `chunk_no`),
  KEY `idx_chunk_quality` (`course_id`, `document_version_id`, `quality_status`, `is_enabled`, `chunk_no`),
  KEY `idx_chunk_asset` (`course_id`, `document_version_id`, `asset_id`),
  KEY `idx_chunk_chapter` (`course_id`, `chapter_id`),
  KEY `idx_chunk_kp` (`course_id`, `chapter_id`, `knowledge_point_id`),
  CONSTRAINT `ck_chunk_point_requires_chapter` CHECK (`knowledge_point_id` IS NULL OR `chapter_id` IS NOT NULL),
  CONSTRAINT `fk_chunk_doc_ver`
    FOREIGN KEY (`course_id`, `document_version_id`) REFERENCES `document_version` (`course_id`, `id`),
  CONSTRAINT `fk_chunk_asset`
    FOREIGN KEY (`course_id`, `document_version_id`, `asset_id`) REFERENCES `document_asset` (`course_id`, `document_version_id`, `id`),
  CONSTRAINT `fk_chunk_chapter`
    FOREIGN KEY (`course_id`, `chapter_id`) REFERENCES `chapter` (`course_id`, `id`),
  CONSTRAINT `fk_chunk_kp`
    FOREIGN KEY (`course_id`, `chapter_id`, `knowledge_point_id`) REFERENCES `knowledge_point` (`course_id`, `chapter_id`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `document_job` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `course_id` BIGINT NOT NULL,
  `document_version_id` BIGINT NOT NULL,
  `job_type` VARCHAR(32) NOT NULL COMMENT 'PARSE / CONVERT_MD / RECHUNK / INDEX',
  `status` VARCHAR(32) NOT NULL DEFAULT 'QUEUED' COMMENT 'QUEUED / RUNNING / SUCCEEDED / FAILED',
  `attempt_no` INT NOT NULL DEFAULT 1,
  `expected_revision` INT NOT NULL DEFAULT 1,
  `pdf_page_from` INT NULL,
  `pdf_page_to` INT NULL,
  `skip_blank_pages` TINYINT(1) NOT NULL DEFAULT 1 COMMENT 'CONVERT_MD 是否跳过纯空白页',
  `lease_expires_at` DATETIME(3) NULL,
  `claimed_at` DATETIME(3) NULL,
  `finished_at` DATETIME(3) NULL,
  `error_code` VARCHAR(64) NULL,
  `error_summary` VARCHAR(1000) NULL,
  `result_digest` CHAR(64) NULL,
  `input_digest` CHAR(64) NULL,
  `index_result` JSON NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_doc_job_ver_type` (`course_id`, `document_version_id`, `job_type`),
  KEY `idx_doc_job_dispatch` (`status`, `lease_expires_at`, `id`),
  CONSTRAINT `fk_doc_job_ver`
    FOREIGN KEY (`course_id`, `document_version_id`) REFERENCES `document_version` (`course_id`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- ============================================================
-- 3. 题库、答题记录与错题汇总
-- ============================================================

CREATE TABLE IF NOT EXISTS `question` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `course_id` BIGINT NOT NULL,
  `current_version_id` BIGINT NULL,
  `availability_status` VARCHAR(16) NOT NULL DEFAULT 'ACTIVE' COMMENT '库内启用标记 ACTIVE / OFFLINE，接口按 current_version_id 映射为 UNPUBLISHED / PUBLISHED / DISABLED',
  `origin_type` VARCHAR(32) NOT NULL DEFAULT 'MANUAL' COMMENT 'MANUAL / CSV_IMPORT',
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_question_course_id` (`course_id`, `id`),
  KEY `idx_question_course_status` (`course_id`, `availability_status`, `id`),
  KEY `idx_question_current_ver` (`course_id`, `id`, `current_version_id`),
  CONSTRAINT `fk_question_course`
    FOREIGN KEY (`course_id`) REFERENCES `course` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `question_asset` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `course_id` BIGINT NOT NULL,
  `file_key` VARCHAR(512) NOT NULL,
  `mime_type` VARCHAR(64) NOT NULL,
  `alt_text` VARCHAR(512) NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_q_asset_course_id` (`course_id`, `id`),
  CONSTRAINT `fk_q_asset_course`
    FOREIGN KEY (`course_id`) REFERENCES `course` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `question_version` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `course_id` BIGINT NOT NULL,
  `question_id` BIGINT NOT NULL,
  `version_no` INT NOT NULL,
  `revision` INT NOT NULL DEFAULT 1,
  `chapter_id` BIGINT NOT NULL,
  `knowledge_point_id` BIGINT NOT NULL,
  `question_type` VARCHAR(32) NOT NULL DEFAULT 'SINGLE_CHOICE',
  `stem` TEXT NOT NULL,
  `stem_images_json` JSON NULL,
  `options_json` JSON NOT NULL,
  `correct_option_key` VARCHAR(16) NOT NULL,
  `explanation` TEXT NOT NULL,
  `explanation_images_json` JSON NULL,
  `difficulty` VARCHAR(16) NOT NULL COMMENT 'EASY / MEDIUM / HARD',
  `source_note` VARCHAR(512) NOT NULL,
  `license_note` VARCHAR(512) NOT NULL,
  `review_status` VARCHAR(32) NOT NULL DEFAULT 'DRAFT',
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_qver_no` (`course_id`, `question_id`, `version_no`),
  UNIQUE KEY `uk_qver_qid` (`course_id`, `question_id`, `id`),
  KEY `idx_qver_kp` (`course_id`, `chapter_id`, `knowledge_point_id`),
  CONSTRAINT `fk_qver_question`
    FOREIGN KEY (`course_id`, `question_id`) REFERENCES `question` (`course_id`, `id`),
  CONSTRAINT `fk_qver_kp`
    FOREIGN KEY (`course_id`, `chapter_id`, `knowledge_point_id`) REFERENCES `knowledge_point` (`course_id`, `chapter_id`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `answer_attempt` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `student_id` BIGINT NOT NULL,
  `course_id` BIGINT NOT NULL,
  `question_id` BIGINT NOT NULL,
  `question_version_id` BIGINT NOT NULL,
  `selected_option_key` VARCHAR(16) NOT NULL,
  `is_correct` TINYINT(1) NOT NULL,
  `submitted_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_attempt_owner` (`student_id`, `course_id`, `question_id`, `id`),
  KEY `idx_attempt_student_course_time` (`student_id`, `course_id`, `submitted_at`, `id`),
  KEY `idx_attempt_qver` (`course_id`, `question_id`, `question_version_id`),
  CONSTRAINT `fk_attempt_student`
    FOREIGN KEY (`student_id`) REFERENCES `app_user` (`id`),
  CONSTRAINT `fk_attempt_qver`
    FOREIGN KEY (`course_id`, `question_id`, `question_version_id`) REFERENCES `question_version` (`course_id`, `question_id`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `wrong_question` (
  `student_id` BIGINT NOT NULL,
  `course_id` BIGINT NOT NULL,
  `question_id` BIGINT NOT NULL,
  `wrong_count` INT NOT NULL DEFAULT 1,
  `first_wrong_at` DATETIME(3) NOT NULL,
  `last_wrong_at` DATETIME(3) NOT NULL,
  `last_wrong_attempt_id` BIGINT NOT NULL,
  PRIMARY KEY (`student_id`, `course_id`, `question_id`),
  KEY `idx_wrong_student_course_time` (`student_id`, `course_id`, `last_wrong_at`, `question_id`),
  KEY `idx_wrong_last_attempt` (`student_id`, `course_id`, `question_id`, `last_wrong_attempt_id`),
  CONSTRAINT `fk_wrong_last_attempt`
    FOREIGN KEY (`student_id`, `course_id`, `question_id`, `last_wrong_attempt_id`)
    REFERENCES `answer_attempt` (`student_id`, `course_id`, `question_id`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- ============================================================
-- 4. 学习计划与任务
-- ============================================================

CREATE TABLE IF NOT EXISTS `learning_plan` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `student_id` BIGINT NOT NULL,
  `course_id` BIGINT NOT NULL,
  `title` VARCHAR(128) NOT NULL,
  `start_date` DATE NOT NULL,
  `end_date` DATE NOT NULL,
  `status` VARCHAR(32) NOT NULL DEFAULT 'ACTIVE' COMMENT 'SCHEDULED / ACTIVE / COMPLETED / EXPIRED',
  `confirmed_at` DATETIME(3) NOT NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_plan_owner` (`student_id`, `course_id`, `id`),
  KEY `idx_plan_owner_status` (`student_id`, `course_id`, `status`, `id`),
  KEY `idx_plan_course` (`course_id`),
  CONSTRAINT `fk_plan_student`
    FOREIGN KEY (`student_id`) REFERENCES `app_user` (`id`),
  CONSTRAINT `fk_plan_course`
    FOREIGN KEY (`course_id`) REFERENCES `course` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `learning_plan_task` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `student_id` BIGINT NOT NULL,
  `course_id` BIGINT NOT NULL,
  `plan_id` BIGINT NOT NULL,
  `knowledge_point_id` BIGINT NULL,
  `title` VARCHAR(255) NOT NULL,
  `scheduled_date` DATE NOT NULL,
  `estimated_minutes` INT NOT NULL,
  `sort_order` INT NOT NULL DEFAULT 0,
  `status` VARCHAR(32) NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING / COMPLETED',
  `completed_at` DATETIME(3) NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `idx_plan_task_plan_order` (`plan_id`, `sort_order`, `id`),
  KEY `idx_plan_task_owner_plan` (`student_id`, `course_id`, `plan_id`),
  KEY `idx_plan_task_kp` (`course_id`, `knowledge_point_id`),
  CONSTRAINT `fk_plan_task_plan`
    FOREIGN KEY (`student_id`, `course_id`, `plan_id`) REFERENCES `learning_plan` (`student_id`, `course_id`, `id`),
  CONSTRAINT `fk_plan_task_kp`
    FOREIGN KEY (`course_id`, `knowledge_point_id`) REFERENCES `knowledge_point` (`course_id`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- ============================================================
-- 5. 会话、问答原文、摘要与引用
-- ============================================================

CREATE TABLE IF NOT EXISTS `chat_conversation` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `student_id` BIGINT NOT NULL,
  `course_id` BIGINT NOT NULL,
  `title` VARCHAR(128) NOT NULL,
  `last_activity_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `active_turn_id` VARCHAR(64) NULL,
  `active_turn_expires_at` DATETIME(3) NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_conv_owner` (`student_id`, `course_id`, `id`),
  KEY `idx_conv_owner_activity` (`student_id`, `course_id`, `last_activity_at`, `id`),
  KEY `idx_conv_course` (`course_id`),
  CONSTRAINT `fk_conv_student`
    FOREIGN KEY (`student_id`) REFERENCES `app_user` (`id`),
  CONSTRAINT `fk_conv_course`
    FOREIGN KEY (`course_id`) REFERENCES `course` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `chat_message` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `student_id` BIGINT NOT NULL,
  `course_id` BIGINT NOT NULL,
  `conversation_id` BIGINT NOT NULL,
  `seq_no` INT NOT NULL,
  `speaker` VARCHAR(16) NOT NULL COMMENT 'STUDENT / ASSISTANT',
  `message_type` VARCHAR(32) NOT NULL DEFAULT 'TEXT',
  `content` MEDIUMTEXT NOT NULL,
  `metadata_json` JSON NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_msg_seq` (`student_id`, `course_id`, `conversation_id`, `seq_no`),
  UNIQUE KEY `uk_msg_id` (`student_id`, `course_id`, `conversation_id`, `id`),
  CONSTRAINT `fk_msg_conv`
    FOREIGN KEY (`student_id`, `course_id`, `conversation_id`) REFERENCES `chat_conversation` (`student_id`, `course_id`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `chat_summary` (
  `student_id` BIGINT NOT NULL,
  `course_id` BIGINT NOT NULL,
  `conversation_id` BIGINT NOT NULL,
  `through_seq_no` INT NOT NULL,
  `summary_text` TEXT NOT NULL,
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`student_id`, `course_id`, `conversation_id`),
  KEY `idx_summary_seq` (`student_id`, `course_id`, `conversation_id`, `through_seq_no`),
  CONSTRAINT `fk_summary_conv`
    FOREIGN KEY (`student_id`, `course_id`, `conversation_id`) REFERENCES `chat_conversation` (`student_id`, `course_id`, `id`),
  CONSTRAINT `fk_summary_seq`
    FOREIGN KEY (`student_id`, `course_id`, `conversation_id`, `through_seq_no`)
    REFERENCES `chat_message` (`student_id`, `course_id`, `conversation_id`, `seq_no`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `chat_message_citation` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `student_id` BIGINT NOT NULL,
  `course_id` BIGINT NOT NULL,
  `conversation_id` BIGINT NOT NULL,
  `reply_message_id` BIGINT NOT NULL,
  `document_version_id` BIGINT NOT NULL,
  `chunk_id` BIGINT NOT NULL,
  `citation_order` INT NOT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_citation_order` (`reply_message_id`, `citation_order`),
  KEY `idx_citation_reply` (`student_id`, `course_id`, `conversation_id`, `reply_message_id`),
  KEY `idx_citation_chunk` (`course_id`, `document_version_id`, `chunk_id`),
  CONSTRAINT `fk_citation_reply`
    FOREIGN KEY (`student_id`, `course_id`, `conversation_id`, `reply_message_id`)
    REFERENCES `chat_message` (`student_id`, `course_id`, `conversation_id`, `id`),
  CONSTRAINT `fk_citation_chunk`
    FOREIGN KEY (`course_id`, `document_version_id`, `chunk_id`)
    REFERENCES `knowledge_chunk` (`course_id`, `document_version_id`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- ============================================================
-- 6. 幂等与审计
-- ============================================================

CREATE TABLE IF NOT EXISTS `operation_request` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `actor_id` BIGINT NOT NULL,
  `scope_key` VARCHAR(128) NOT NULL,
  `operation_type` VARCHAR(64) NOT NULL,
  `request_key` VARCHAR(128) NOT NULL,
  `request_digest` VARCHAR(128) NOT NULL,
  `status` VARCHAR(32) NOT NULL COMMENT 'PROCESSING / SUCCEEDED / FAILED',
  `result_resource_id` VARCHAR(64) NULL,
  `response_json` JSON NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_op_req` (`actor_id`, `scope_key`, `operation_type`, `request_key`),
  CONSTRAINT `fk_op_req_actor`
    FOREIGN KEY (`actor_id`) REFERENCES `app_user` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `audit_event` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `actor_id` BIGINT NOT NULL,
  `course_id` BIGINT NULL,
  `action` VARCHAR(64) NOT NULL,
  `target_type` VARCHAR(64) NOT NULL,
  `target_id` VARCHAR(64) NOT NULL,
  `target_version_id` VARCHAR(64) NULL,
  `result_status` VARCHAR(32) NOT NULL,
  `trace_id` VARCHAR(64) NOT NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `idx_audit_trace` (`trace_id`),
  KEY `idx_audit_course_time` (`course_id`, `created_at`, `id`),
  KEY `idx_audit_actor` (`actor_id`),
  CONSTRAINT `fk_audit_actor`
    FOREIGN KEY (`actor_id`) REFERENCES `app_user` (`id`),
  CONSTRAINT `fk_audit_course`
    FOREIGN KEY (`course_id`) REFERENCES `course` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `student_course_bookmark` (
  `student_id` BIGINT NOT NULL,
  `course_id` BIGINT NOT NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`student_id`, `course_id`),
  KEY `idx_scb_student_time` (`student_id`, `updated_at`, `course_id`),
  CONSTRAINT `fk_scb_student`
    FOREIGN KEY (`student_id`) REFERENCES `app_user` (`id`) ON DELETE CASCADE,
  CONSTRAINT `fk_scb_course`
    FOREIGN KEY (`course_id`) REFERENCES `course` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- ============================================================
-- 7. 补充当前发布版本指针复合外键（按 07-数据库设计 第 8 节后置添加）
-- ============================================================

DROP PROCEDURE IF EXISTS `sp_add_current_version_fks`;
DELIMITER $$
CREATE PROCEDURE `sp_add_current_version_fks`()
BEGIN
  IF NOT EXISTS (
    SELECT 1 FROM information_schema.TABLE_CONSTRAINTS
    WHERE CONSTRAINT_SCHEMA = DATABASE()
      AND TABLE_NAME = 'course_document'
      AND CONSTRAINT_NAME = 'fk_doc_current_version'
  ) THEN
    ALTER TABLE `course_document`
      ADD CONSTRAINT `fk_doc_current_version`
      FOREIGN KEY (`course_id`, `id`, `current_version_id`)
      REFERENCES `document_version` (`course_id`, `document_id`, `id`);
  END IF;

  IF NOT EXISTS (
    SELECT 1 FROM information_schema.TABLE_CONSTRAINTS
    WHERE CONSTRAINT_SCHEMA = DATABASE()
      AND TABLE_NAME = 'question'
      AND CONSTRAINT_NAME = 'fk_question_current_version'
  ) THEN
    ALTER TABLE `question`
      ADD CONSTRAINT `fk_question_current_version`
      FOREIGN KEY (`course_id`, `id`, `current_version_id`)
      REFERENCES `question_version` (`course_id`, `question_id`, `id`);
  END IF;
END$$
DELIMITER ;

CALL `sp_add_current_version_fks`();
DROP PROCEDURE IF EXISTS `sp_add_current_version_fks`;

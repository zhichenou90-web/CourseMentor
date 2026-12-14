-- 在选中的业务库执行。保留原账号和外键，支持重复执行。
SET @cm_mail_ddl = IF(EXISTS (
  SELECT 1 FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'app_user' AND COLUMN_NAME = 'email'
), 'DO 0', 'ALTER TABLE app_user ADD COLUMN email VARCHAR(254) CHARACTER SET ascii COLLATE ascii_bin NULL AFTER login_name');
PREPARE cm_mail_stmt FROM @cm_mail_ddl;
EXECUTE cm_mail_stmt;
DEALLOCATE PREPARE cm_mail_stmt;

SET @cm_mail_ddl = IF(EXISTS (
  SELECT 1 FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'app_user' AND COLUMN_NAME = 'email_verified_at'
), 'DO 0', 'ALTER TABLE app_user ADD COLUMN email_verified_at DATETIME(3) NULL AFTER email');
PREPARE cm_mail_stmt FROM @cm_mail_ddl;
EXECUTE cm_mail_stmt;
DEALLOCATE PREPARE cm_mail_stmt;

SET @cm_mail_ddl = IF(EXISTS (
  SELECT 1 FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'app_user' AND COLUMN_NAME = 'session_version'
), 'DO 0', 'ALTER TABLE app_user ADD COLUMN session_version BIGINT NOT NULL DEFAULT 0 AFTER password_hash');
PREPARE cm_mail_stmt FROM @cm_mail_ddl;
EXECUTE cm_mail_stmt;
DEALLOCATE PREPARE cm_mail_stmt;

SET @cm_mail_ddl = IF(EXISTS (
  SELECT 1 FROM information_schema.STATISTICS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'app_user' AND INDEX_NAME = 'uk_app_user_email'
), 'DO 0', 'ALTER TABLE app_user ADD UNIQUE KEY uk_app_user_email (email)');
PREPARE cm_mail_stmt FROM @cm_mail_ddl;
EXECUTE cm_mail_stmt;
DEALLOCATE PREPARE cm_mail_stmt;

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

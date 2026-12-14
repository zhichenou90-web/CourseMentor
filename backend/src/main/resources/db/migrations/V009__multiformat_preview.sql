-- V009：多格式教学资料支持（原件格式标识 source_format 与后台转码预览文件键 preview_file_key）。
-- 幂等脚本：支持在已有 V008 业务库上安全重复执行。

SET @cm_v9_ddl = IF(EXISTS (
  SELECT 1 FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'document_version' AND COLUMN_NAME = 'source_format'
), 'DO 0', "ALTER TABLE document_version ADD COLUMN source_format VARCHAR(16) NOT NULL DEFAULT 'PDF' AFTER original_file_key");
PREPARE cm_v9_stmt FROM @cm_v9_ddl;
EXECUTE cm_v9_stmt;
DEALLOCATE PREPARE cm_v9_stmt;

SET @cm_v9_ddl = IF(EXISTS (
  SELECT 1 FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'document_version' AND COLUMN_NAME = 'preview_file_key'
), 'DO 0', 'ALTER TABLE document_version ADD COLUMN preview_file_key VARCHAR(512) NULL AFTER parsed_file_key');
PREPARE cm_v9_stmt FROM @cm_v9_ddl;
EXECUTE cm_v9_stmt;
DEALLOCATE PREPARE cm_v9_stmt;

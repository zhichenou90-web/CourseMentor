-- V010：DocMind 标准化图文 Markdown 入库支持（document_version 新增 markdown_file_key）。
-- 幂等脚本：支持在已有 V009 业务库上安全重复执行。

SET @cm_v10_ddl = IF(EXISTS (
  SELECT 1 FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'document_version' AND COLUMN_NAME = 'markdown_file_key'
), 'DO 0', 'ALTER TABLE document_version ADD COLUMN markdown_file_key VARCHAR(512) NULL AFTER preview_file_key');
PREPARE cm_v10_stmt FROM @cm_v10_ddl;
EXECUTE cm_v10_stmt;
DEALLOCATE PREPARE cm_v10_stmt;

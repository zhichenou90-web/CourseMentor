-- V011：标准 Markdown 转换任务持久化跳过空白页开关（document_job 新增 skip_blank_pages）。
-- 幂等脚本：支持在已有 V010 业务库上安全重复执行。

SET @cm_v11_ddl = IF(EXISTS (
  SELECT 1 FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'document_job' AND COLUMN_NAME = 'skip_blank_pages'
), 'DO 0', 'ALTER TABLE document_job ADD COLUMN skip_blank_pages TINYINT(1) NOT NULL DEFAULT 1 COMMENT ''CONVERT_MD 是否跳过纯空白页'' AFTER pdf_page_to');
PREPARE cm_v11_stmt FROM @cm_v11_ddl;
EXECUTE cm_v11_stmt;
DEALLOCATE PREPARE cm_v11_stmt;

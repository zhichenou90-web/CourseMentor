-- 为索引任务保存冻结输入与两路索引产物覆盖报告。
SET @cm_index_ddl = IF(EXISTS (
  SELECT 1 FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='document_job' AND COLUMN_NAME='input_digest'
), 'DO 0', 'ALTER TABLE document_job ADD COLUMN input_digest CHAR(64) NULL');
PREPARE cm_index_stmt FROM @cm_index_ddl;
EXECUTE cm_index_stmt;
DEALLOCATE PREPARE cm_index_stmt;

SET @cm_index_ddl = IF(EXISTS (
  SELECT 1 FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='document_job' AND COLUMN_NAME='index_result'
), 'DO 0', 'ALTER TABLE document_job ADD COLUMN index_result JSON NULL');
PREPARE cm_index_stmt FROM @cm_index_ddl;
EXECUTE cm_index_stmt;
DEALLOCATE PREPARE cm_index_stmt;

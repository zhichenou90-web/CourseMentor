-- 在选中的业务库中执行。保留原任务，并支持重复执行。
SET @cm_task_ddl = IF(EXISTS (
  SELECT 1 FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'document_job' AND COLUMN_NAME = 'expected_revision'
), 'DO 0', 'ALTER TABLE document_job ADD COLUMN expected_revision INT NOT NULL DEFAULT 1 AFTER attempt_no');
PREPARE cm_task_stmt FROM @cm_task_ddl;
EXECUTE cm_task_stmt;
DEALLOCATE PREPARE cm_task_stmt;
SET @cm_task_ddl = IF(EXISTS (
  SELECT 1 FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'document_job' AND COLUMN_NAME = 'result_digest'
), 'DO 0', 'ALTER TABLE document_job ADD COLUMN result_digest CHAR(64) NULL AFTER error_summary');
PREPARE cm_task_stmt FROM @cm_task_ddl;
EXECUTE cm_task_stmt;
DEALLOCATE PREPARE cm_task_stmt;

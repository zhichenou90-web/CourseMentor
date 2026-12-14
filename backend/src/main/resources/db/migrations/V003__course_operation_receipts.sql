-- 在已选定的业务库中执行。保留既有记录，可重复执行。
SET @cm_receipt_sql = IF(EXISTS (
  SELECT 1 FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'operation_request' AND COLUMN_NAME = 'response_json'
), 'SELECT 1', 'ALTER TABLE operation_request ADD COLUMN response_json JSON NULL AFTER result_resource_id');
PREPARE cm_receipt_stmt FROM @cm_receipt_sql;
EXECUTE cm_receipt_stmt;
DEALLOCATE PREPARE cm_receipt_stmt;

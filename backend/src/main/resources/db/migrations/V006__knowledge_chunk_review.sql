-- 为候选切片增加标题、类型、来源键、修订号及审核备注，并为切片任务保存页范围。
-- 选择业务库后执行。既有切片保留并按正文处理。
SET @cm_chunk_ddl = IF(EXISTS (
  SELECT 1 FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'knowledge_chunk' AND COLUMN_NAME = 'title'
), 'DO 0', 'ALTER TABLE knowledge_chunk ADD COLUMN title VARCHAR(180) NULL AFTER chunk_no');
PREPARE cm_chunk_stmt FROM @cm_chunk_ddl;
EXECUTE cm_chunk_stmt;
DEALLOCATE PREPARE cm_chunk_stmt;

SET @cm_chunk_ddl = IF(EXISTS (
  SELECT 1 FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'knowledge_chunk' AND COLUMN_NAME = 'kind'
), 'DO 0', 'ALTER TABLE knowledge_chunk ADD COLUMN kind VARCHAR(16) NOT NULL DEFAULT ''TEXT'' AFTER title');
PREPARE cm_chunk_stmt FROM @cm_chunk_ddl;
EXECUTE cm_chunk_stmt;
DEALLOCATE PREPARE cm_chunk_stmt;

SET @cm_chunk_ddl = IF(EXISTS (
  SELECT 1 FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'knowledge_chunk' AND COLUMN_NAME = 'origin_key'
), 'DO 0', 'ALTER TABLE knowledge_chunk ADD COLUMN origin_key VARCHAR(40) NULL AFTER kind');
PREPARE cm_chunk_stmt FROM @cm_chunk_ddl;
EXECUTE cm_chunk_stmt;
DEALLOCATE PREPARE cm_chunk_stmt;

SET @cm_chunk_ddl = IF(EXISTS (
  SELECT 1 FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'knowledge_chunk' AND COLUMN_NAME = 'revision'
), 'DO 0', 'ALTER TABLE knowledge_chunk ADD COLUMN revision INT NOT NULL DEFAULT 1 AFTER origin_key');
PREPARE cm_chunk_stmt FROM @cm_chunk_ddl;
EXECUTE cm_chunk_stmt;
DEALLOCATE PREPARE cm_chunk_stmt;

SET @cm_chunk_ddl = IF(EXISTS (
  SELECT 1 FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'knowledge_chunk' AND COLUMN_NAME = 'review_note'
), 'DO 0', 'ALTER TABLE knowledge_chunk ADD COLUMN review_note VARCHAR(512) NULL AFTER review_status');
PREPARE cm_chunk_stmt FROM @cm_chunk_ddl;
EXECUTE cm_chunk_stmt;
DEALLOCATE PREPARE cm_chunk_stmt;

SET @cm_chunk_ddl = IF(EXISTS (
  SELECT 1 FROM information_schema.STATISTICS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'knowledge_chunk' AND INDEX_NAME = 'uk_chunk_origin'
), 'DO 0', 'ALTER TABLE knowledge_chunk ADD UNIQUE KEY uk_chunk_origin(course_id,document_version_id,origin_key)');
PREPARE cm_chunk_stmt FROM @cm_chunk_ddl;
EXECUTE cm_chunk_stmt;
DEALLOCATE PREPARE cm_chunk_stmt;

SET @cm_chunk_ddl = IF(EXISTS (
  SELECT 1 FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'document_job' AND COLUMN_NAME = 'pdf_page_from'
), 'DO 0', 'ALTER TABLE document_job ADD COLUMN pdf_page_from INT NULL AFTER expected_revision');
PREPARE cm_chunk_stmt FROM @cm_chunk_ddl;
EXECUTE cm_chunk_stmt;
DEALLOCATE PREPARE cm_chunk_stmt;

SET @cm_chunk_ddl = IF(EXISTS (
  SELECT 1 FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'document_job' AND COLUMN_NAME = 'pdf_page_to'
), 'DO 0', 'ALTER TABLE document_job ADD COLUMN pdf_page_to INT NULL AFTER pdf_page_from');
PREPARE cm_chunk_stmt FROM @cm_chunk_ddl;
EXECUTE cm_chunk_stmt;
DEALLOCATE PREPARE cm_chunk_stmt;

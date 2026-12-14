-- V008：资料入库自动化（入库页码范围、图示资产、三档质检、自动目录推荐、索引就绪自动发布）与带图题库资产表。
-- 幂等脚本：支持在已有 V007 业务库上安全重复执行。

-- 1. 扩展 document_version：可选入库页码范围与索引就绪自动发布标记
SET @cm_v8_ddl = IF(EXISTS (
  SELECT 1 FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'document_version' AND COLUMN_NAME = 'ingest_page_from'
), 'DO 0', 'ALTER TABLE document_version ADD COLUMN ingest_page_from INT NULL AFTER parsed_file_key');
PREPARE cm_v8_stmt FROM @cm_v8_ddl;
EXECUTE cm_v8_stmt;
DEALLOCATE PREPARE cm_v8_stmt;

SET @cm_v8_ddl = IF(EXISTS (
  SELECT 1 FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'document_version' AND COLUMN_NAME = 'ingest_page_to'
), 'DO 0', 'ALTER TABLE document_version ADD COLUMN ingest_page_to INT NULL AFTER ingest_page_from');
PREPARE cm_v8_stmt FROM @cm_v8_ddl;
EXECUTE cm_v8_stmt;
DEALLOCATE PREPARE cm_v8_stmt;

SET @cm_v8_ddl = IF(EXISTS (
  SELECT 1 FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'document_version' AND COLUMN_NAME = 'auto_publish_on_index_ready'
), 'DO 0', 'ALTER TABLE document_version ADD COLUMN auto_publish_on_index_ready TINYINT(1) NOT NULL DEFAULT 0 AFTER ingest_page_to');
PREPARE cm_v8_stmt FROM @cm_v8_ddl;
EXECUTE cm_v8_stmt;
DEALLOCATE PREPARE cm_v8_stmt;

-- 同步表列默认值，与 08-接口设计 枚举对齐（不影响既有行数据）
ALTER TABLE document_version
  ALTER COLUMN review_status SET DEFAULT 'DRAFT',
  ALTER COLUMN index_status SET DEFAULT 'NOT_READY';

ALTER TABLE document_job
  ALTER COLUMN status SET DEFAULT 'QUEUED';

-- 2. 新增资料图示/裁片资产表 document_asset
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
  `extract_source` VARCHAR(24) NOT NULL DEFAULT 'EMBEDDED' COMMENT 'EMBEDDED / VECTOR_CROP / MANUAL',
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_doc_asset_ver_id` (`course_id`, `document_version_id`, `id`),
  UNIQUE KEY `uk_doc_asset_ver_key` (`course_id`, `document_version_id`, `asset_key`),
  KEY `idx_doc_asset_page` (`course_id`, `document_version_id`, `pdf_page`),
  CONSTRAINT `fk_doc_asset_ver`
    FOREIGN KEY (`course_id`, `document_version_id`) REFERENCES `document_version` (`course_id`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- 3. 扩展 knowledge_chunk：关联图示资产、自动质检分级与自动目录推荐标记
SET @cm_v8_ddl = IF(EXISTS (
  SELECT 1 FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'knowledge_chunk' AND COLUMN_NAME = 'asset_id'
), 'DO 0', 'ALTER TABLE knowledge_chunk ADD COLUMN asset_id BIGINT NULL AFTER knowledge_point_id');
PREPARE cm_v8_stmt FROM @cm_v8_ddl;
EXECUTE cm_v8_stmt;
DEALLOCATE PREPARE cm_v8_stmt;

SET @cm_v8_ddl = IF(EXISTS (
  SELECT 1 FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'knowledge_chunk' AND COLUMN_NAME = 'quality_status'
), 'DO 0', "ALTER TABLE knowledge_chunk ADD COLUMN quality_status VARCHAR(16) NOT NULL DEFAULT 'PASS' COMMENT 'PASS / WARNING / ERROR' AFTER printed_page_label");
PREPARE cm_v8_stmt FROM @cm_v8_ddl;
EXECUTE cm_v8_stmt;
DEALLOCATE PREPARE cm_v8_stmt;

SET @cm_v8_ddl = IF(EXISTS (
  SELECT 1 FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'knowledge_chunk' AND COLUMN_NAME = 'quality_flags_json'
), 'DO 0', 'ALTER TABLE knowledge_chunk ADD COLUMN quality_flags_json JSON NULL AFTER quality_status');
PREPARE cm_v8_stmt FROM @cm_v8_ddl;
EXECUTE cm_v8_stmt;
DEALLOCATE PREPARE cm_v8_stmt;

SET @cm_v8_ddl = IF(EXISTS (
  SELECT 1 FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'knowledge_chunk' AND COLUMN_NAME = 'auto_classified'
), 'DO 0', 'ALTER TABLE knowledge_chunk ADD COLUMN auto_classified TINYINT(1) NOT NULL DEFAULT 0 AFTER quality_flags_json');
PREPARE cm_v8_stmt FROM @cm_v8_ddl;
EXECUTE cm_v8_stmt;
DEALLOCATE PREPARE cm_v8_stmt;

SET @cm_v8_ddl = IF(EXISTS (
  SELECT 1 FROM information_schema.STATISTICS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'knowledge_chunk' AND INDEX_NAME = 'idx_chunk_quality'
), 'DO 0', 'ALTER TABLE knowledge_chunk ADD KEY idx_chunk_quality (course_id, document_version_id, quality_status, is_enabled, chunk_no)');
PREPARE cm_v8_stmt FROM @cm_v8_ddl;
EXECUTE cm_v8_stmt;
DEALLOCATE PREPARE cm_v8_stmt;

SET @cm_v8_ddl = IF(EXISTS (
  SELECT 1 FROM information_schema.STATISTICS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'knowledge_chunk' AND INDEX_NAME = 'idx_chunk_asset'
), 'DO 0', 'ALTER TABLE knowledge_chunk ADD KEY idx_chunk_asset (course_id, document_version_id, asset_id)');
PREPARE cm_v8_stmt FROM @cm_v8_ddl;
EXECUTE cm_v8_stmt;
DEALLOCATE PREPARE cm_v8_stmt;

SET @cm_v8_ddl = IF(EXISTS (
  SELECT 1 FROM information_schema.TABLE_CONSTRAINTS
  WHERE CONSTRAINT_SCHEMA = DATABASE() AND TABLE_NAME = 'knowledge_chunk' AND CONSTRAINT_NAME = 'fk_chunk_asset'
), 'DO 0', 'ALTER TABLE knowledge_chunk ADD CONSTRAINT fk_chunk_asset FOREIGN KEY (course_id, document_version_id, asset_id) REFERENCES document_asset (course_id, document_version_id, id)');
PREPARE cm_v8_stmt FROM @cm_v8_ddl;
EXECUTE cm_v8_stmt;
DEALLOCATE PREPARE cm_v8_stmt;

-- 4. 新增题库静态图片资产表 question_asset（物理独立于知识库，不向量化）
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

-- 5. 扩展 question_version：题干与解析配图资产标识列表
SET @cm_v8_ddl = IF(EXISTS (
  SELECT 1 FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'question_version' AND COLUMN_NAME = 'stem_images_json'
), 'DO 0', 'ALTER TABLE question_version ADD COLUMN stem_images_json JSON NULL AFTER stem');
PREPARE cm_v8_stmt FROM @cm_v8_ddl;
EXECUTE cm_v8_stmt;
DEALLOCATE PREPARE cm_v8_stmt;

SET @cm_v8_ddl = IF(EXISTS (
  SELECT 1 FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'question_version' AND COLUMN_NAME = 'explanation_images_json'
), 'DO 0', 'ALTER TABLE question_version ADD COLUMN explanation_images_json JSON NULL AFTER explanation');
PREPARE cm_v8_stmt FROM @cm_v8_ddl;
EXECUTE cm_v8_stmt;
DEALLOCATE PREPARE cm_v8_stmt;

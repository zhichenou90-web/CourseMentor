-- 在已选择的旧版业务库中执行。迁移前停止业务写入并备份。
-- 每段 DDL 可重入。未知状态或不完整的旧切片须先由管理员核对。
DROP PROCEDURE IF EXISTS cm_step2_upgrade;
DELIMITER $$
CREATE PROCEDURE cm_step2_upgrade()
BEGIN
  IF EXISTS (SELECT 1 FROM course WHERE status NOT IN ('DRAFT','PUBLISHED','OFFLINE','UNPUBLISHED'))
     OR EXISTS (SELECT 1 FROM knowledge_chunk WHERE knowledge_point_id IS NOT NULL AND chapter_id IS NULL) THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = '迁移前请核对课程状态和切片章节归属';
  END IF;

  IF NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS
                 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'course' AND COLUMN_NAME = 'revision') THEN
    ALTER TABLE course ADD COLUMN `revision` INT NOT NULL DEFAULT 1 AFTER status;
  END IF;

  IF NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS
                 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'chapter' AND COLUMN_NAME = 'revision') THEN
    ALTER TABLE chapter ADD COLUMN `revision` INT NOT NULL DEFAULT 1 AFTER status;
  END IF;

  IF NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS
                 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'knowledge_point' AND COLUMN_NAME = 'revision') THEN
    ALTER TABLE knowledge_point ADD COLUMN `revision` INT NOT NULL DEFAULT 1 AFTER status;
  END IF;

  IF NOT EXISTS (SELECT 1 FROM information_schema.TABLE_CONSTRAINTS
                 WHERE CONSTRAINT_SCHEMA = DATABASE() AND TABLE_NAME = 'course' AND CONSTRAINT_NAME = 'ck_course_status') THEN
    UPDATE course SET status = 'UNPUBLISHED' WHERE status = 'OFFLINE';
    ALTER TABLE course MODIFY COLUMN `status` VARCHAR(16) NOT NULL DEFAULT 'DRAFT' COMMENT 'DRAFT / PUBLISHED / UNPUBLISHED',
      ADD CONSTRAINT ck_course_status CHECK (`status` IN ('DRAFT', 'PUBLISHED', 'UNPUBLISHED'));
  END IF;

  IF NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS
                 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'document_version' AND COLUMN_NAME = 'legacy_allowed_scope') THEN
    ALTER TABLE document_version CHANGE COLUMN allowed_scope `legacy_allowed_scope` VARCHAR(32) NULL COMMENT '旧版授权说明，仅供人工核对';
  END IF;

  IF NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS
                 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'document_version' AND COLUMN_NAME = 'local_demo_use') THEN
    ALTER TABLE document_version ADD COLUMN `local_demo_use` BIT(1) NOT NULL DEFAULT b'0' AFTER legacy_allowed_scope;
  END IF;

  IF NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS
                 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'document_version' AND COLUMN_NAME = 'student_preview_allowed') THEN
    ALTER TABLE document_version ADD COLUMN `student_preview_allowed` BIT(1) NOT NULL DEFAULT b'0' AFTER local_demo_use;
  END IF;

  IF NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS
                 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'document_version' AND COLUMN_NAME = 'external_text_processing_allowed') THEN
    ALTER TABLE document_version ADD COLUMN `external_text_processing_allowed` BIT(1) NOT NULL DEFAULT b'0' AFTER student_preview_allowed;
  END IF;

  IF NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS
                 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'document_version' AND COLUMN_NAME = 'external_image_processing_allowed') THEN
    ALTER TABLE document_version ADD COLUMN `external_image_processing_allowed` BIT(1) NOT NULL DEFAULT b'0' AFTER external_text_processing_allowed;
  END IF;

  IF NOT EXISTS (SELECT 1 FROM information_schema.TABLE_CONSTRAINTS
                 WHERE CONSTRAINT_SCHEMA = DATABASE() AND TABLE_NAME = 'knowledge_chunk' AND CONSTRAINT_NAME = 'ck_chunk_point_requires_chapter') THEN
    ALTER TABLE knowledge_chunk ADD CONSTRAINT ck_chunk_point_requires_chapter CHECK (`knowledge_point_id` IS NULL OR `chapter_id` IS NOT NULL);
  END IF;

END$$
DELIMITER ;
CALL cm_step2_upgrade();
DROP PROCEDURE cm_step2_upgrade;

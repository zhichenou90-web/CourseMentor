-- 仅在独立验证库使用。样本事务结束后回滚。
DROP PROCEDURE IF EXISTS cm_verify_step2;
DELIMITER $$
CREATE PROCEDURE cm_verify_step2()
BEGIN
  DECLARE c1, c2, ch1, ch2, kp1, kp2, doc_id, ver_id BIGINT;
  DECLARE rejected BOOLEAN DEFAULT FALSE;
  DECLARE EXIT HANDLER FOR SQLEXCEPTION BEGIN ROLLBACK; RESIGNAL; END;
  IF DATABASE() NOT LIKE 'cm!_verify!_%' ESCAPE '!' THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = '请在专用 cm_verify_ 验证库中执行';
  END IF;
  START TRANSACTION;
  INSERT INTO course(course_code,title) VALUES ('step2_a','样本甲');
  SET c1=LAST_INSERT_ID();
  INSERT INTO course(course_code,title) VALUES ('step2_b','样本乙');
  SET c2=LAST_INSERT_ID();
  INSERT INTO chapter(course_id,title) VALUES (c1,'对照章');
  SET ch1=LAST_INSERT_ID();
  INSERT INTO chapter(course_id,title) VALUES (c2,'对照章');
  SET ch2=LAST_INSERT_ID();
  INSERT INTO knowledge_point(course_id,chapter_id,title) VALUES (c1,ch1,'排序');
  SET kp1=LAST_INSERT_ID();
  INSERT INTO knowledge_point(course_id,chapter_id,title) VALUES (c2,ch2,'排序');
  SET kp2=LAST_INSERT_ID();
  UPDATE course SET status='UNPUBLISHED', revision=revision+1 WHERE id=c1 AND revision=1;
  IF ROW_COUNT() <> 1 THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='首次更新失败'; END IF;
  UPDATE course SET title='过期修改', revision=revision+1 WHERE id=c1 AND revision=1;
  IF ROW_COUNT() <> 0 THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='过期修订号仍可更新'; END IF;
  INSERT INTO course_document(course_id) VALUES(c1);
  SET doc_id=LAST_INSERT_ID();
  INSERT INTO document_version(course_id,document_id,version_no,title,original_file_key,source_note,license_note)
    VALUES(c1,doc_id,1,'自编样本','sample','自编','测试用');
  SET ver_id=LAST_INSERT_ID();
  IF EXISTS (SELECT 1 FROM document_version WHERE id=ver_id AND
      (local_demo_use OR student_preview_allowed OR external_text_processing_allowed OR external_image_processing_allowed)) THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='未确认授权应全部关闭';
  END IF;
  UPDATE document_version SET external_text_processing_allowed=1 WHERE id=ver_id;
  IF (SELECT external_image_processing_allowed FROM document_version WHERE id=ver_id) THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='外发文本和外发图片必须独立';
  END IF;
  INSERT INTO knowledge_chunk(course_id,document_version_id,chapter_id,knowledge_point_id,chunk_no,content,pdf_page_from,pdf_page_to)
    VALUES(c1,ver_id,NULL,NULL,1,'待整理',1,1),(c1,ver_id,ch1,kp1,2,'同课',1,1);
  BEGIN
    DECLARE CONTINUE HANDLER FOR 3819 SET rejected=TRUE;
    UPDATE knowledge_chunk SET chapter_id=NULL WHERE document_version_id=ver_id AND chunk_no=2;
  END;
  IF NOT rejected THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='遗漏章节应被拒绝'; END IF;
  SET rejected=FALSE;
  BEGIN
    DECLARE CONTINUE HANDLER FOR 1452 SET rejected=TRUE;
    UPDATE knowledge_chunk SET knowledge_point_id=kp2 WHERE document_version_id=ver_id AND chunk_no=2;
  END;
  IF NOT rejected THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='跨课程知识点应被拒绝'; END IF;
  ROLLBACK;
END$$
DELIMITER ;
CALL cm_verify_step2();
DROP PROCEDURE cm_verify_step2;

-- V013: 新增学生课程收藏（加入我的课程）表，与答题/对话/学习计划记录合并驱动「我的课程」与「最近学习」

CREATE TABLE IF NOT EXISTS `student_course_bookmark` (
  `student_id` BIGINT NOT NULL,
  `course_id` BIGINT NOT NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`student_id`, `course_id`),
  KEY `idx_scb_student_time` (`student_id`, `updated_at`, `course_id`),
  CONSTRAINT `fk_scb_student`
    FOREIGN KEY (`student_id`) REFERENCES `app_user` (`id`) ON DELETE CASCADE,
  CONSTRAINT `fk_scb_course`
    FOREIGN KEY (`course_id`) REFERENCES `course` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

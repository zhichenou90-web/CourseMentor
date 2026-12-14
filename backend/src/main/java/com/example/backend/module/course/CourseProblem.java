package com.example.backend.module.course;

import org.springframework.http.HttpStatus;

/** 表示课程目录的校验、资源不存在和并发冲突错误。 */
final class CourseProblem extends RuntimeException {
    final HttpStatus status;
    final String code;
    final CourseCatalogMapper.Readiness dependencies;

    /** 构造不附带资源依赖明细的课程错误。 */
    CourseProblem(HttpStatus status, String code, String message) {
        this(status, code, message, null);
    }

    /** 构造课程错误并按需附带发布内容依赖数量。 */
    CourseProblem(HttpStatus status, String code, String message, CourseCatalogMapper.Readiness dependencies) {
        super(message);
        this.status = status;
        this.code = code;
        this.dependencies = dependencies;
    }

    /** 统一返回课程或目录节点找不到时的业务错误。 */
    static CourseProblem missing() {
        return new CourseProblem(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "课程或目录节点不存在。");
    }

    /** 创建课程状态或归属相关的冲突错误。 */
    static CourseProblem conflict(String code, String message) {
        return new CourseProblem(HttpStatus.CONFLICT, code, message);
    }
}

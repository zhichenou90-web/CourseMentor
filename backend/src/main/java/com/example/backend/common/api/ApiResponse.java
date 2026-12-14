package com.example.backend.common.api;

/**
 * 统一成功响应包装（遵循 docs/08-接口设计.md：{ "data": ..., "requestId": "..." }）。
 */
public record ApiResponse<T>(T data, String requestId) {

    /** 将业务数据和请求标识封装成统一成功响应。 */
    public static <T> ApiResponse<T> of(T data, String requestId) {
        return new ApiResponse<>(data, requestId);
    }
}

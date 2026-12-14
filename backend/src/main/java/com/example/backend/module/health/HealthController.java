package com.example.backend.module.health;

import com.example.backend.common.api.ApiResponse;
import com.example.backend.common.web.RequestIdFilter;
import com.example.backend.config.AppProperties;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 公开与内部最小健康检查接口，用于骨架阶段验证三端连通、MySQL 8.0.46 连接及内部双向凭证。
 */
@RestController
public class HealthController {

    private final JdbcTemplate jdbcTemplate;
    private final RestClient aiServiceRestClient;
    private final AppProperties properties;

    /** 注入数据库、AI 客户端和运行配置供健康检查使用。 */
    public HealthController(
            JdbcTemplate jdbcTemplate,
            RestClient aiServiceRestClient,
            AppProperties properties
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.aiServiceRestClient = aiServiceRestClient;
        this.properties = properties;
    }

    /** 汇总数据库、本地目录及可选的 FastAPI 检查结果，非管理员仅返回脱敏状态。 */
    @GetMapping("/api/v1/health")
    public ApiResponse<Map<String, Object>> publicHealth(
            @RequestParam(name = "checkAi", defaultValue = "true") boolean checkAi,
            Authentication authentication,
            HttpServletRequest request
    ) {
        String requestId = RequestIdFilter.currentRequestId(request);
        boolean isAdmin = authentication != null && authentication.getAuthorities().stream()
                .anyMatch(authority -> "ROLE_ADMIN".equals(authority.getAuthority()));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("service", "course-mentor-backend");

        Map<String, Object> dbInfo = checkDatabase();
        result.put("database", isAdmin ? dbInfo : Map.of("status", dbInfo.get("status")));

        Map<String, Object> storageInfo = checkStorage();
        if (isAdmin) {
            result.put("storage", storageInfo);
        }

        boolean dbUp = "UP".equals(dbInfo.get("status"));
        boolean storageReady = storageInfo.values().stream().allMatch(Boolean.TRUE::equals);
        boolean aiUp = true;
        if (checkAi) {
            Map<String, Object> aiInfo = checkAiService(requestId);
            result.put("aiService", isAdmin ? aiInfo : Map.of("status", aiInfo.get("status")));
            aiUp = "UP".equals(aiInfo.get("status"));
        }

        result.put("status", (dbUp && storageReady && aiUp) ? "UP" : "DEGRADED");
        return ApiResponse.of(result, requestId);
    }

    /** 向已通过服务鉴权的调用方返回后端存活状态。 */
    @GetMapping("/internal/v1/health")
    public ApiResponse<Map<String, Object>> internalHealth(HttpServletRequest request) {
        String requestId = RequestIdFilter.currentRequestId(request);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("service", "course-mentor-backend-internal");
        result.put("status", "UP");
        return ApiResponse.of(result, requestId);
    }

    /** 检查数据库版本、当前业务库和表数量。 */
    private Map<String, Object> checkDatabase() {
        Map<String, Object> info = new LinkedHashMap<>();
        try {
            String version = jdbcTemplate.queryForObject("SELECT VERSION()", String.class);
            String schema = jdbcTemplate.queryForObject("SELECT DATABASE()", String.class);
            Integer tableCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE()",
                    Integer.class
            );
            info.put("status", "UP");
            info.put("version", version);
            info.put("schema", schema);
            info.put("tableCount", tableCount);
        } catch (Exception ex) {
            info.put("status", "DOWN");
            info.put("error", ex.getClass().getSimpleName());
        }
        return info;
    }

    /** 检查原件、解析产物及向量索引目录是否存在。 */
    private Map<String, Object> checkStorage() {
        Map<String, Object> info = new LinkedHashMap<>();
        Path root = Path.of(properties.getStorage().getDataRoot()).toAbsolutePath().normalize();
        info.put("rawExists", Files.isDirectory(root.resolve("raw")));
        info.put("parsedExists", Files.isDirectory(root.resolve("parsed")));
        info.put("chromaExists", Files.isDirectory(root.resolve("chroma")));
        return info;
    }

    /** 带服务凭据调用 FastAPI 并核对返回的请求标识。 */
    private Map<String, Object> checkAiService(String requestId) {
        Map<String, Object> info = new LinkedHashMap<>();
        try {
            Map<String, Object> response = aiServiceRestClient.get()
                    .uri("/internal/v1/health")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + properties.getAi().getOutboundToken())
                    .header(RequestIdFilter.HEADER_NAME, requestId)
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {});
            Object dataObj = response != null ? response.get("data") : null;
            if (dataObj instanceof Map<?, ?> dataMap && requestId.equals(response.get("requestId"))) {
                info.put("status", dataMap.get("status"));
                info.put("pythonVersion", dataMap.get("pythonVersion"));
                info.put("modules", dataMap.get("modules"));
            } else {
                info.put("status", "DOWN");
            }
        } catch (Exception ex) {
            info.put("status", "DOWN");
            info.put("error", ex.getClass().getSimpleName());
        }
        return info;
    }
}

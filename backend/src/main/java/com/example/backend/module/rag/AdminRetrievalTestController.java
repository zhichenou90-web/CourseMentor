package com.example.backend.module.rag;

import com.example.backend.common.api.ApiResponse;
import com.example.backend.common.web.RequestIdFilter;
import com.example.backend.config.AppProperties;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.security.Principal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 提供管理员在知识库模块执行课程内混合检索与重排测试的公开接口。 */
@RestController
@RequestMapping("/api/v1/admin/courses/{courseId}")
class AdminRetrievalTestController {
    private static final Logger log = LoggerFactory.getLogger(AdminRetrievalTestController.class);
    private static final Set<String> TEST_TOOLS = Set.of("retrieval_scope", "retrieval_chunks", "evidence_resolution");

    private final RagEvidenceService evidence;
    private final ExecutionRegistry registry;
    private final RestClient aiClient;
    private final AppProperties properties;
    private final ObjectMapper json;

    /** 注入证据范围服务、执行凭据注册表与在线 AI 调用客户端。 */
    AdminRetrievalTestController(
            RagEvidenceService evidence,
            ExecutionRegistry registry,
            @Qualifier("aiExecutionRestClient") RestClient aiClient,
            AppProperties properties,
            ObjectMapper json
    ) {
        this.evidence = evidence;
        this.registry = registry;
        this.aiClient = aiClient;
        this.properties = properties;
        this.json = json;
    }

    /** 在指定课程的已发布有效版本范围内执行双路检索、融合与重排测试，返回各阶段诊断详情。 */
    @PostMapping("/retrieval-tests")
    ApiResponse<Object> runTest(
            @PathVariable long courseId,
            @Valid @RequestBody RagData.RetrievalTestRequest body,
            Principal admin,
            HttpServletRequest request
    ) {
        String traceId = RequestIdFilter.currentRequestId(request);
        String query = body.query().strip();
        if (query.isEmpty()) {
            throw new RagError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "请输入要测试的检索问题。");
        }
        var scope = evidence.retrievalScope(courseId, body.chapterId(), body.knowledgePointId(), false);
        if (scope.publishedVersions().isEmpty()) {
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("scope", scope);
            empty.put("queryInfo", Map.of("originalQuery", query, "subQueries", List.of(query)));
            empty.put("stages", List.of());
            empty.put("evidence", List.of());
            empty.put("excluded", List.of());
            empty.put("outcome", "NO_PUBLISHED_DOCUMENTS");
            empty.put("timingsMs", Map.of("total", 0));
            return ApiResponse.of(empty, traceId);
        }

        long startedAt = System.currentTimeMillis();
        var exec = registry.issue(
                "RETRIEVAL_TEST",
                Long.parseLong(admin.getName()),
                "ADMIN",
                courseId,
                body.chapterId(),
                body.knowledgePointId(),
                TEST_TOOLS,
                scope.scopeRevision(),
                60
        );
        try {
            var context = new RagData.ExecutionContext(
                    exec.executionId(),
                    exec.entry(),
                    Long.toString(exec.courseId()),
                    exec.actorRole(),
                    exec.chapterId() == null ? null : Long.toString(exec.chapterId()),
                    exec.knowledgePointId() == null ? null : Long.toString(exec.knowledgePointId()),
                    exec.deadlineAt(),
                    List.copyOf(exec.allowedTools()),
                    exec.scopeRevision()
            );
            var payload = new RagData.RetrievalTestAiRequest(
                    context, query, context.chapterId(), context.knowledgePointId());
            String raw = aiClient.post()
                    .uri("/internal/v1/rag/retrieval-tests")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + properties.getAi().getOutboundToken())
                    .header(ExecutionRegistry.TOKEN_HEADER, exec.token())
                    .header(RequestIdFilter.HEADER_NAME, traceId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve()
                    .body(String.class);
            if (raw == null || raw.isBlank()) {
                throw new RagError(HttpStatus.BAD_GATEWAY, "AI_BAD_RESPONSE", "AI 检索服务返回空响应。");
            }
            JsonNode tree = json.readTree(raw);
            JsonNode data = tree.has("data") ? tree.get("data") : tree;
            log.info("Retrieval test completed requestId={} courseId={} scopeVersions={} outcome={} elapsedMs={}",
                    traceId, courseId, scope.publishedVersions().size(),
                    data.path("outcome").asString("UNKNOWN"), System.currentTimeMillis() - startedAt);
            return ApiResponse.of(data, traceId);
        } catch (ResourceAccessException ex) {
            boolean timeout = isTimeout(ex);
            log.warn("Retrieval test transport failure requestId={} courseId={} timeout={}", traceId, courseId, timeout);
            throw new RagError(
                    timeout ? HttpStatus.GATEWAY_TIMEOUT : HttpStatus.SERVICE_UNAVAILABLE,
                    timeout ? "AI_TIMEOUT" : "DEPENDENCY_UNAVAILABLE",
                    timeout ? "检索服务响应超时，请稍后重试。" : "检索服务暂不可用，请检查 AI 服务是否已启动。"
            );
        } catch (RestClientException ex) {
            if (isTimeout(ex)) {
                log.warn("Retrieval test read timeout requestId={} courseId={}", traceId, courseId);
                throw new RagError(HttpStatus.GATEWAY_TIMEOUT, "AI_TIMEOUT", "检索服务响应超时，请稍后重试。");
            }
            log.warn("Retrieval test downstream error requestId={} courseId={} error={}", traceId, courseId, ex.getClass().getSimpleName());
            throw new RagError(HttpStatus.BAD_GATEWAY, "AI_BAD_RESPONSE", "检索服务调用失败，请稍后重试。");
        } finally {
            registry.revoke(exec.executionId());
        }
    }

    /** 沿异常因果链判断本次下游调用失败是否由读取或请求超时引起（最多回溯 10 层）。 */
    private static boolean isTimeout(Throwable ex) {
        Throwable cur = ex;
        for (int depth = 0; cur != null && depth < 10; depth++, cur = cur.getCause()) {
            if (cur instanceof SocketTimeoutException || cur instanceof HttpTimeoutException) {
                return true;
            }
        }
        return false;
    }
}

package com.example.backend.module.rag;

import com.example.backend.config.AppProperties;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** 管理在线 AI 执行的短期可信上下文与 HMAC 执行凭据，防止越权与重放。 */
@Component
public class ExecutionRegistry {
    public static final String TOKEN_HEADER = "X-Execution-Token";

    private final AppProperties properties;
    private final ConcurrentHashMap<String, Record> active = new ConcurrentHashMap<>();

    /** 注入配置以派生短期执行凭据签名密钥。 */
    public ExecutionRegistry(AppProperties properties) {
        this.properties = properties;
    }

    /** 保存在服务端内存中受信任的执行上下文。 */
    public record Record(
            String executionId,
            String entry,
            long actorId,
            String actorRole,
            long courseId,
            Long chapterId,
            Long knowledgePointId,
            Long conversationId,
            Instant deadlineAt,
            Set<String> allowedTools,
            String scopeRevision,
            String token
    ) {}

    /** 为当前已认证请求签发绑定身份、课程、工具许可与有效期的执行记录。 */
    public Record issue(
            String entry,
            long actorId,
            String actorRole,
            long courseId,
            Long chapterId,
            Long knowledgePointId,
            Set<String> allowedTools,
            String scopeRevision,
            int ttlSeconds
    ) {
        return issue(entry, actorId, actorRole, courseId, chapterId, knowledgePointId, null,
                allowedTools, scopeRevision, ttlSeconds);
    }

    /** 为绑定指定会话的在线问答请求签发短期执行记录。 */
    public Record issue(
            String entry,
            long actorId,
            String actorRole,
            long courseId,
            Long chapterId,
            Long knowledgePointId,
            Long conversationId,
            Set<String> allowedTools,
            String scopeRevision,
            int ttlSeconds
    ) {
        purgeExpired();
        String executionId = "exec-" + UUID.randomUUID().toString().replace("-", "");
        Instant deadline = Instant.now().plusSeconds(Math.max(15, ttlSeconds));
        Set<String> tools = Set.copyOf(allowedTools);
        String token = sign(executionId, actorId, actorRole, courseId, deadline);
        Record record = new Record(executionId, entry, actorId, actorRole, courseId,
                chapterId, knowledgePointId, conversationId, deadline, tools, scopeRevision, token);
        active.put(executionId, record);
        return record;
    }

    /** 校验来自 FastAPI 的短期执行凭据、有效期及工具许可，返回服务端权威上下文。 */
    public Record verify(String executionId, String token, String requiredTool) {
        Record record = active.get(executionId);
        if (record == null) {
            throw new RagError(HttpStatus.FORBIDDEN, "EXECUTION_TOKEN_FORBIDDEN", "执行凭据不存在或已释放。");
        }
        if (token == null || token.length() != 64 || !MessageDigest.isEqual(
                token.getBytes(StandardCharsets.US_ASCII), record.token().getBytes(StandardCharsets.US_ASCII))) {
            throw new RagError(HttpStatus.FORBIDDEN, "EXECUTION_TOKEN_FORBIDDEN", "执行凭据签名无效。");
        }
        if (!record.deadlineAt().isAfter(Instant.now())) {
            active.remove(executionId);
            throw new RagError(HttpStatus.CONFLICT, "EXECUTION_EXPIRED", "执行凭据已过期。");
        }
        if (requiredTool != null && !record.allowedTools().contains(requiredTool)) {
            throw new RagError(HttpStatus.FORBIDDEN, "TOOL_NOT_ALLOWED", "当前执行范围未授权调用此工具。");
        }
        return record;
    }

    /** 执行结束后立即撤销短期凭据，避免同凭据被滞后调用。 */
    public void revoke(String executionId) {
        if (executionId != null) {
            active.remove(executionId);
        }
    }

    /** 定期清理已过期的内存记录，保持注册表有界。 */
    private void purgeExpired() {
        Instant now = Instant.now();
        active.entrySet().removeIf(entry -> !entry.getValue().deadlineAt().isAfter(now));
    }

    /** 使用服务出站凭据派生本次执行专属的 HMAC-SHA256 令牌。 */
    private String sign(String executionId, long actorId, String role, long courseId, Instant deadline) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(
                    properties.getAi().getOutboundToken().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            String payload = "execution:" + executionId + ":" + actorId + ":" + role + ":" + courseId
                    + ":" + deadline.toEpochMilli();
            return HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("无法签发在线执行凭据", ex);
        }
    }
}

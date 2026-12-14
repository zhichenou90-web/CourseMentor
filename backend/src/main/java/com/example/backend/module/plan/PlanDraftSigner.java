package com.example.backend.module.plan;

import com.example.backend.config.AppProperties;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Objects;

/** 为学习计划草案签发并验签服务端 HMAC-SHA256 确认凭据，防止篡改、跨账号或跨课程确认。 */
@Component
public class PlanDraftSigner {
    private static final long DRAFT_TTL_SECONDS = 1800L;

    private final AppProperties properties;
    private final ObjectMapper json;

    /** 注入配置以派生计划草案签名密钥，不复用浏览器会话令牌。 */
    public PlanDraftSigner(AppProperties properties, ObjectMapper json) {
        this.properties = properties;
        this.json = json;
    }

    /** 签发绑定本人、课程、草案摘要、确认幂等键与过期时间的签名凭据。 */
    public SignedDraft sign(long studentId, long courseId, PlanData.PlanDraft draft, String confirmationKey) {
        Instant expiresAt = Instant.now().plusSeconds(DRAFT_TTL_SECONDS);
        String digest = digestDraft(draft);
        String payload = studentId + "|" + courseId + "|" + confirmationKey + "|" + expiresAt.getEpochSecond() + "|" + digest;
        String encodedPayload = Base64.getUrlEncoder().withoutPadding().encodeToString(payload.getBytes(StandardCharsets.UTF_8));
        String sig = hmac(encodedPayload);
        return new SignedDraft(encodedPayload + "." + sig, expiresAt);
    }

    /** 校验草案凭据签名、归属、内容摘要及有效期；篡改返 422，过期返 409 DRAFT_EXPIRED。 */
    public VerifiedDraft verify(long studentId, long courseId, PlanData.PlanDraft draft, String token, String idempotencyKey) {
        if (token == null || !token.contains(".")) {
            throw new PlanError(HttpStatus.UNPROCESSABLE_ENTITY, "DRAFT_INVALID", "计划草案凭据格式无效，请重新生成草案。");
        }
        String[] parts = token.split("\\.", 2);
        String encodedPayload = parts[0];
        String providedSig = parts[1];
        String expectedSig = hmac(encodedPayload);
        if (!MessageDigest.isEqual(providedSig.getBytes(StandardCharsets.US_ASCII), expectedSig.getBytes(StandardCharsets.US_ASCII))) {
            throw new PlanError(HttpStatus.UNPROCESSABLE_ENTITY, "DRAFT_INVALID", "计划草案凭据签名校验未通过，请重新生成草案。");
        }
        String decoded;
        try {
            decoded = new String(Base64.getUrlDecoder().decode(encodedPayload), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ex) {
            throw new PlanError(HttpStatus.UNPROCESSABLE_ENTITY, "DRAFT_INVALID", "计划草案凭据无法解析。");
        }
        String[] fields = decoded.split("\\|", 5);
        if (fields.length != 5) {
            throw new PlanError(HttpStatus.UNPROCESSABLE_ENTITY, "DRAFT_INVALID", "计划草案凭据结构损坏。");
        }
        long tokenStudent = Long.parseLong(fields[0]);
        long tokenCourse = Long.parseLong(fields[1]);
        String tokenConfirmKey = fields[2];
        Instant expiresAt = Instant.ofEpochSecond(Long.parseLong(fields[3]));
        String tokenDigest = fields[4];

        if (tokenStudent != studentId || tokenCourse != courseId) {
            throw new PlanError(HttpStatus.UNPROCESSABLE_ENTITY, "DRAFT_INVALID", "计划草案与当前学生或课程不匹配。");
        }
        if (!Objects.equals(tokenDigest, digestDraft(draft))) {
            throw new PlanError(HttpStatus.UNPROCESSABLE_ENTITY, "DRAFT_INVALID", "提交的计划草案内容已被修改，请重新生成草案后再确认。");
        }
        if (idempotencyKey != null && !idempotencyKey.isBlank() && !Objects.equals(tokenConfirmKey, idempotencyKey)) {
            throw new PlanError(HttpStatus.UNPROCESSABLE_ENTITY, "DRAFT_INVALID", "确认请求的 Idempotency-Key 与草案确认键不一致。");
        }
        if (!expiresAt.isAfter(Instant.now())) {
            throw new PlanError(HttpStatus.CONFLICT, "DRAFT_EXPIRED", "计划草案已过期", "该计划草案已超过有效期，请重新生成草案后再保存。");
        }
        return new VerifiedDraft(tokenConfirmKey, expiresAt, tokenDigest);
    }

    /** 计算规范化草案对象的 SHA-256 摘要，保证客户端无法篡改任务与日期。 */
    public String digestDraft(PlanData.PlanDraft draft) {
        try {
            byte[] bytes = json.writeValueAsString(draft).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("无法计算计划草案摘要", ex);
        }
    }

    /** 使用服务出站凭据派生独立域密钥并计算 HMAC-SHA256 签名。 */
    private String hmac(String message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            byte[] keyBytes = ("plan-draft-v1:" + properties.getAi().getOutboundToken()).getBytes(StandardCharsets.UTF_8);
            mac.init(new SecretKeySpec(keyBytes, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(message.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("无法签发计划草案凭据", ex);
        }
    }

    /** 承载新签发的草案凭据字符串及过期时间。 */
    public record SignedDraft(String token, Instant expiresAt) {}

    /** 承载验签通过后的确认键、有效期与草案摘要。 */
    public record VerifiedDraft(String confirmationKey, Instant expiresAt, String digest) {}
}

package com.example.backend.module.auth;

import com.example.backend.config.AppProperties;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/** 管理邮件验证码、学生注册、邮箱快捷登录、绑定邮箱和密码重置的事务与发送配额。 */
@Service
class EmailAccountService {

    /** 区分注册、密码重置、邮箱快捷登录与绑定邮箱四种验证码用途。 */
    enum Purpose {
        REGISTER,
        RESET_PASSWORD,
        LOGIN,
        BIND_EMAIL
    }

    /** 密码策略：8 至 128 位，且同时包含英文字母与数字。 */
    static final Pattern PASSWORD_POLICY = Pattern.compile("^(?=.*[A-Za-z])(?=.*\\d).{8,128}$");

    /** 保存当前验证码的会话绑定、摘要、尝试次数与有效期。 */
    record Challenge(String id, String sessionDigest, String codeDigest, int attempts,
                     LocalDateTime sentAt, LocalDateTime expiresAt) {
    }

    /** 携带邮箱账号流程的 HTTP 状态和业务错误码。 */
    static final class AccountError extends RuntimeException {
        final HttpStatus status;
        final String code;

        /** 创建账号流程异常并保存面向客户端的错误信息。 */
        AccountError(HttpStatus status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }
    }

    /** 封装刚注册或刚验证登录通过的账号认证行与可见用户资料。 */
    record AuthenticatedAccount(AccountMapper.LoginRow loginRow, UserView profile) {
    }

    private static final Logger log = LoggerFactory.getLogger(EmailAccountService.class);
    private static final int CODE_MINUTES = 10;
    private static final int MAX_ATTEMPTS = 5;
    private static final int RESEND_SECONDS = 60;
    private final SecureRandom random = new SecureRandom();
    private final Clock clock = Clock.systemUTC();
    private final JdbcTemplate db;
    private final TransactionTemplate transactions;
    private final PasswordEncoder passwords;
    private final AccountMapper accounts;
    private final JavaMailSender mail;
    private final boolean enabled;
    private final String secret;
    private final String sender;
    private final boolean devLogEnabled;
    private final String smtpHost;
    private final Path devMailLogPath;

    /** 初始化数据库、事务、密码编码、邮件发送和运行配置依赖。 */
    EmailAccountService(
            JdbcTemplate db,
            TransactionTemplate transactions,
            PasswordEncoder passwords,
            AccountMapper accounts,
            JavaMailSender mail,
            AppProperties properties,
            @Value("${app.account-mail.enabled}") boolean enabled,
            @Value("${app.account-mail.secret}") String secret,
            @Value("${app.account-mail.from}") String sender,
            @Value("${app.account-mail.dev-log-enabled:false}") boolean devLogEnabled,
            @Value("${spring.mail.host:127.0.0.1}") String smtpHost
    ) {
        this.db = db;
        this.transactions = transactions;
        this.passwords = passwords;
        this.accounts = accounts;
        this.mail = mail;
        this.enabled = enabled;
        this.secret = secret;
        this.sender = sender;
        this.devLogEnabled = devLogEnabled;
        this.smtpHost = smtpHost == null ? "" : smtpHost.strip();
        this.devMailLogPath = Paths.get(properties.getStorage().getDataRoot())
                .resolve("local")
                .resolve("dev-mail.log")
                .toAbsolutePath()
                .normalize();
    }

    /** 邮箱功能启用时检查发信地址和验证码摘要密钥。 */
    @PostConstruct
    void checkConfiguration() {
        if (enabled && (secret.strip().length() < 32 || sender.isBlank())) {
            throw new IllegalStateException("启用邮件账号功能时须配置独立密钥及发信地址。");
        }
    }

    /** 去除地址首尾空白并统一为小写，供验证码和登录查询使用。 */
    static String normalize(String email) {
        return email.strip().toLowerCase(Locale.ROOT);
    }

    /** 清除不可见 Unicode 控制字符与格式字符（如零宽空格）并修剪首尾空白。 */
    static String sanitizeDisplayText(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replaceAll("[\\p{Cc}\\p{Cf}]", "").strip();
    }

    /** 校验密码是否满足 8 至 128 位且同时包含字母与数字的安全规则。 */
    static void validatePasswordPolicy(String password) {
        if (password == null || !PASSWORD_POLICY.matcher(password).matches()) {
            throw new AccountError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_PASSWORD_POLICY",
                    "密码须为 8 至 128 位，且同时包含英文字母和数字。");
        }
    }

    /** 检查发送配额和重发间隔，持久化验证码摘要后向符合条件的地址发送邮件。 */
    void send(String email, Purpose purpose, String sessionId, String remoteAddress) {
        requireEnabled();
        LocalDateTime now = LocalDateTime.now(clock);
        String code = String.format(Locale.ROOT, "%06d", random.nextInt(1_000_000));
        String id = UUID.randomUUID().toString();
        String sessionDigest = digest("session", sessionId);
        boolean deliver = Boolean.TRUE.equals(transactions.execute(status -> {
            LocalDateTime window = now.truncatedTo(ChronoUnit.HOURS);
            // 固定顺序获取配额和挑战行锁，发送邮件在事务提交后执行。
            takeQuota("GLOBAL", "all", window, 100);
            takeQuota("IP", remoteAddress, window, 10);
            takeQuota("EMAIL", email, window, 3);
            db.update("""
                    INSERT INTO email_verification(email, purpose, challenge_id, session_digest, sent_at, expires_at)
                    VALUES (?, ?, ?, ?, '2000-01-01 00:00:00', '2000-01-01 00:00:00')
                    ON DUPLICATE KEY UPDATE attempts = attempts
                    """, email, purpose.name(), id, sessionDigest);
            Challenge previous = lock(email, purpose);
            if (previous.sentAt().plusSeconds(RESEND_SECONDS).isAfter(now)) {
                throw rateLimited();
            }
            boolean eligible = eligibleForMail(email, purpose);
            db.update("""
                    UPDATE email_verification SET challenge_id = ?, session_digest = ?, code_digest = ?,
                      attempts = 0, sent_at = ?, expires_at = ?
                    WHERE email = ? AND purpose = ?
                    """, id, sessionDigest, eligible ? digest("code:" + id, code) : null,
                    now, now.plusMinutes(CODE_MINUTES), email, purpose.name());
            return eligible;
        }));
        if (!deliver) return;

        var message = new SimpleMailMessage();
        message.setFrom(sender);
        message.setTo(email);
        message.setSubject(subjectFor(purpose));
        message.setText(bodyFor(purpose, code));
        try {
            mail.send(message);
        } catch (MailException ex) {
            if (canWriteDevMailFallback()) {
                writeDevMailLog(email, purpose, message.getSubject(), message.getText());
                return;
            }
            db.update("UPDATE email_verification SET code_digest = NULL WHERE email = ? AND purpose = ? AND challenge_id = ?",
                    email, purpose.name(), id);
            throw new AccountError(HttpStatus.SERVICE_UNAVAILABLE, "MAIL_DELIVERY_UNAVAILABLE", "邮件暂时无法发送，请稍后重试。");
        }
    }

    /** 核销注册验证码、创建已验证邮箱的学生账号，并返回用于直接签发会话的认证信息。 */
    AuthenticatedAccount registerAndLoad(String email, String sessionId, String code, String displayName, String password) {
        requireEnabled();
        validatePasswordPolicy(password);
        String cleanName = sanitizeDisplayText(displayName);
        if (cleanName.isEmpty() || cleanName.length() > 32) {
            throw new AccountError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_DISPLAY_NAME", "昵称须为 1 至 32 个字符。");
        }
        long userId = Objects.requireNonNull(transactions.execute(status -> {
            if (!consume(email, Purpose.REGISTER, sessionId, code)) {
                throw invalidCodeError();
            }
            try {
                var holder = new GeneratedKeyHolder();
                String encoded = passwords.encode(password);
                String loginName = "student-" + UUID.randomUUID();
                db.update(con -> {
                    PreparedStatement ps = con.prepareStatement("""
                            INSERT INTO app_user(login_name, email, email_verified_at, display_name, role, password_hash)
                            VALUES (?, ?, UTC_TIMESTAMP(3), ?, 'STUDENT', ?)
                            """, Statement.RETURN_GENERATED_KEYS);
                    ps.setString(1, loginName);
                    ps.setString(2, email);
                    ps.setString(3, cleanName);
                    ps.setString(4, encoded);
                    return ps;
                }, holder);
                Number key = holder.getKey();
                if (key == null) {
                    throw new IllegalStateException("创建学生账号未返回主键");
                }
                return key.longValue();
            } catch (DuplicateKeyException ex) {
                throw new AccountError(HttpStatus.CONFLICT, "REGISTRATION_UNAVAILABLE", "此邮箱无法注册，请尝试登录或重置密码。");
            }
        }));
        var row = accounts.loginById(userId);
        var profile = accounts.findActiveProfileById(userId);
        if (row == null || profile == null) {
            throw new IllegalStateException("刚创建的用户无法加载完整资料");
        }
        return new AuthenticatedAccount(row, profile);
    }

    /** 核销邮箱登录验证码，校验账号活跃状态并返回认证投影。 */
    AuthenticatedAccount verifyEmailLogin(String email, String sessionId, String code) {
        requireEnabled();
        return transactions.execute(status -> {
            if (!consume(email, Purpose.LOGIN, sessionId, code)) {
                throw invalidCodeError();
            }
            var row = accounts.loginByEmail(email);
            if (row == null || !"ACTIVE".equals(row.accountStatus())
                    || !("ADMIN".equals(row.role()) || "STUDENT".equals(row.role()))) {
                throw invalidCodeError();
            }
            var profile = accounts.activeProfile(row.id(), row.sessionVersion());
            if (profile == null) {
                throw invalidCodeError();
            }
            return new AuthenticatedAccount(row, profile);
        });
    }

    /** 为已登录账号核销绑定邮箱验证码，更新绑定地址并返回最新用户资料。 */
    UserView verifyBindEmail(long userId, String email, String sessionId, String code) {
        requireEnabled();
        transactions.executeWithoutResult(status -> {
            if (!consume(email, Purpose.BIND_EMAIL, sessionId, code)) {
                throw invalidCodeError();
            }
            try {
                int updated = db.update("""
                        UPDATE app_user
                        SET email = ?, email_verified_at = UTC_TIMESTAMP(3), updated_at = UTC_TIMESTAMP(3)
                        WHERE id = ? AND account_status = 'ACTIVE'
                        """, email, userId);
                if (updated != 1) {
                    throw new AccountError(HttpStatus.CONFLICT, "ACCOUNT_UNAVAILABLE", "当前账号状态不可用，无法绑定邮箱。");
                }
            } catch (DuplicateKeyException ex) {
                throw new AccountError(HttpStatus.CONFLICT, "EMAIL_ALREADY_USED", "该邮箱已被其他账号占用，请更换邮箱后再试。");
            }
        });
        return accounts.findActiveProfileById(userId);
    }

    /** 核销重置验证码，更新密码摘要并递增会话版本。 */
    void resetPassword(String email, String sessionId, String code, String password) {
        requireEnabled();
        validatePasswordPolicy(password);
        transactions.executeWithoutResult(status -> {
            if (!consume(email, Purpose.RESET_PASSWORD, sessionId, code)) {
                throw invalidCodeError();
            }
            int count = db.update("""
                    UPDATE app_user SET password_hash = ?, session_version = session_version + 1, updated_at = UTC_TIMESTAMP(3)
                    WHERE email = ? AND email_verified_at IS NOT NULL
                      AND role = 'STUDENT' AND account_status = 'ACTIVE'
                    """, passwords.encode(password), email);
            if (count != 1) {
                throw invalidCodeError();
            }
        });
    }

    /** 根据验证码用途生成清晰的中文邮件主题。 */
    private static String subjectFor(Purpose purpose) {
        return switch (purpose) {
            case REGISTER -> "CourseMentor 注册验证码";
            case RESET_PASSWORD -> "CourseMentor 重置密码验证码";
            case LOGIN -> "CourseMentor 邮箱登录验证码";
            case BIND_EMAIL -> "CourseMentor 绑定邮箱验证码";
        };
    }

    /** 根据验证码用途生成带有效期的中文邮件正文。 */
    private static String bodyFor(Purpose purpose, String code) {
        String action = switch (purpose) {
            case REGISTER -> "完成学生账号注册";
            case RESET_PASSWORD -> "重置登录密码";
            case LOGIN -> "快捷登录 CourseMentor 学习工作台";
            case BIND_EMAIL -> "绑定或更换账号安全邮箱";
        };
        return "验证码：" + code + "\n你正在申请" + action + "，请在 " + CODE_MINUTES
                + " 分钟内使用该验证码，切勿泄露给他人。若非本人操作，请忽略此邮件。";
    }

    /** 判断是否允许在本地无回环 SMTP 时将验证码写入受控调试日志。 */
    private boolean canWriteDevMailFallback() {
        return devLogEnabled && ("127.0.0.1".equalsIgnoreCase(smtpHost) || "localhost".equalsIgnoreCase(smtpHost));
    }

    /** 仅限本地开发开启 {@code devLogEnabled} 且本机无 SMTP 时，记录模拟邮件内容至受控日志文件。 */
    private void writeDevMailLog(String email, Purpose purpose, String subject, String body) {
        try {
            Files.createDirectories(devMailLogPath.getParent());
            String entry = String.format(Locale.ROOT,
                    "[%s] to=%s purpose=%s subject=%s%n%s%n---%n",
                    Instant.now(), email, purpose.name(), subject, body);
            Files.writeString(devMailLogPath, entry, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            log.info("已写入本地开发邮件调试日志（to={} purpose={} path={}）", email, purpose, devMailLogPath);
        } catch (IOException ex) {
            throw new AccountError(HttpStatus.SERVICE_UNAVAILABLE, "MAIL_DELIVERY_UNAVAILABLE", "邮件暂时无法发送，请稍后重试。");
        }
    }

    /** 加锁检查用途对应的验证码，在尝试上限内更新计数并核销有效验证码。 */
    private boolean consume(String email, Purpose purpose, String sessionId, String code) {
        Challenge challenge = lock(email, purpose);
        if (challenge == null || challenge.codeDigest() == null || challenge.attempts() >= MAX_ATTEMPTS
                || !challenge.expiresAt().isAfter(LocalDateTime.now(clock))
                || !equal(challenge.sessionDigest(), digest("session", sessionId))) return false;
        boolean matches = equal(challenge.codeDigest(), digest("code:" + challenge.id(), code));
        String nextDigest = matches || challenge.attempts() + 1 >= MAX_ATTEMPTS ? null : challenge.codeDigest();
        db.update("""
                UPDATE email_verification SET attempts = attempts + 1, code_digest = ?
                WHERE email = ? AND purpose = ?
                """, nextDigest, email, purpose.name());
        return matches;
    }

    /** 锁定指定邮箱和用途的验证码记录，供并发校验和更新使用。 */
    private Challenge lock(String email, Purpose purpose) {
        List<Challenge> results = db.query("""
                SELECT challenge_id, session_digest, code_digest, attempts, sent_at, expires_at
                FROM email_verification WHERE email = ? AND purpose = ? FOR UPDATE
                """, (rs, n) -> new Challenge(rs.getString(1), rs.getString(2), rs.getString(3), rs.getInt(4),
                rs.getObject(5, LocalDateTime.class), rs.getObject(6, LocalDateTime.class)), email, purpose.name());
        return results.isEmpty() ? null : results.get(0);
    }

    /** 根据验证码用途判断目标邮箱是否允许实际发送邮件，防止未授权枚举或覆盖占用。 */
    private boolean eligibleForMail(String email, Purpose purpose) {
        if (purpose == Purpose.REGISTER || purpose == Purpose.BIND_EMAIL) {
            return Boolean.FALSE.equals(db.queryForObject(
                    "SELECT EXISTS(SELECT 1 FROM app_user WHERE email = ?)", Boolean.class, email));
        }
        if (purpose == Purpose.LOGIN) {
            return Boolean.TRUE.equals(db.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM app_user WHERE email = ? AND email_verified_at IS NOT NULL
                      AND account_status = 'ACTIVE' AND role IN ('ADMIN', 'STUDENT'))
                    """, Boolean.class, email));
        }
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM app_user WHERE email = ? AND email_verified_at IS NOT NULL
                  AND role = 'STUDENT' AND account_status = 'ACTIVE')
                """, Boolean.class, email));
    }

    /** 在同一事务中按范围、主体和小时窗口占用一份发送配额。 */
    private void takeQuota(String scope, String subject, LocalDateTime window, int limit) {
        String key = digest("quota:" + scope, subject);
        db.update("""
                INSERT INTO email_send_quota(scope, subject_digest, window_start, requests)
                VALUES (?, ?, ?, 0) ON DUPLICATE KEY UPDATE requests = requests
                """, scope, key, window);
        int count = db.update("""
                UPDATE email_send_quota SET requests = requests + 1
                WHERE scope = ? AND subject_digest = ? AND window_start = ? AND requests < ?
                """, scope, key, window, limit);
        if (count == 0) throw rateLimited();
    }

    /** 构造验证码发送过于频繁时的业务错误。 */
    private static AccountError rateLimited() {
        return new AccountError(HttpStatus.TOO_MANY_REQUESTS, "VERIFICATION_RATE_LIMITED",
                "验证码请求过于频繁，请稍后重试。");
    }

    /** 构造验证码无效或过期时的统一错误提示。 */
    private static AccountError invalidCodeError() {
        return new AccountError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_EMAIL_CODE",
                "验证码无效、已过期，或当前邮箱不适用此操作，请在原浏览器重新获取。");
    }

    /** 检查邮箱功能开关，供注册、发信、登录、绑定及重置入口复用。 */
    private void requireEnabled() {
        if (!enabled) {
            throw new AccountError(HttpStatus.SERVICE_UNAVAILABLE, "ACCOUNT_MAIL_DISABLED", "邮箱账号服务尚未启用。");
        }
    }

    /** 以字节摘要比较会话绑定和验证码结果。 */
    private static boolean equal(String first, String second) {
        return MessageDigest.isEqual(first.getBytes(StandardCharsets.US_ASCII), second.getBytes(StandardCharsets.US_ASCII));
    }

    /** 以用途和内容生成带独立密钥的 HMAC 摘要。 */
    private String digest(String scope, String value) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal((scope + "\n" + value).getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("无法生成账号校验摘要", ex);
        }
    }
}

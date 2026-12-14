package com.example.backend;

import com.example.backend.config.AppProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mockingDetails;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 验证个人中心资料/头像/偏好修改、绑定邮箱、改密会话轮换以及管理员用户管理接口的正确性与安全性。
 */
@SpringBootTest(properties = {
        "app.account-mail.enabled=true",
        "app.account-mail.secret=only-for-profile-test-7fd71c3ccd3b"
})
@AutoConfigureMockMvc
@Transactional
class AccountProfileTests {

    private static final String AUTH = "/api/v1/auth";
    private static final String ACCOUNT = "/api/v1/account";
    private static final String ADMIN_USERS = "/api/v1/admin/users";
    private static final String CSRF = "X-CSRF-Token";
    private static final Pattern CODE = Pattern.compile("验证码：([0-9]{6})");
    private static final byte[] MINIMAL_PNG = new byte[]{
            (byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n',
            0, 0, 0, 13, 'I', 'H', 'D', 'R',
            0, 0, 0, 1, 0, 0, 0, 1, 8, 6, 0, 0, 0, 0x1F, 0x15, (byte) 0xC4, (byte) 0x89,
            0, 0, 0, 0, 'I', 'E', 'N', 'D', (byte) 0xAE, 'B', '`', (byte) 0x82
    };

    private final String studentPass = "StudentPass123";
    private final String adminPass = "AdminPass123";
    private final String studentLogin = "stu-prof-" + UUID.randomUUID();
    private final String adminLogin = "adm-prof-" + UUID.randomUUID();
    private final List<Path> cleanupFiles = new ArrayList<>();

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired PasswordEncoder encoder;
    @Autowired ObjectMapper json;
    @Autowired SqlSessionTemplate sqlSession;
    @Autowired AppProperties properties;
    @MockitoBean JavaMailSender mail;

    /** 创建独立的学生与管理员测试夹具。 */
    @BeforeEach
    void setupAccounts() {
        db.update("INSERT INTO app_user(login_name, display_name, role, password_hash) VALUES (?, ?, 'STUDENT', ?)",
                studentLogin, "测试学习者", encoder.encode(studentPass));
        db.update("INSERT INTO app_user(login_name, display_name, role, password_hash) VALUES (?, ?, 'ADMIN', ?)",
                adminLogin, "测试教研员", encoder.encode(adminPass));
    }

    /** 清理测试期间写入本地磁盘的临时头像文件。 */
    @AfterEach
    void cleanupAvatars() {
        for (Path p : cleanupFiles) {
            try {
                Files.deleteIfExists(p);
            } catch (Exception ignored) {
                // 忽略测试清理异常
            }
        }
    }

    /** 验证未登录拒绝对个人资料与头像访问，已登录用户可更新资料、预设头像及学习偏好。 */
    @Test
    void updatesProfileAndPreferencesWithPersistence() throws Exception {
        mvc.perform(get(ACCOUNT + "/profile")).andExpect(status().isUnauthorized());
        mvc.perform(get(ACCOUNT + "/avatar")).andExpect(status().isUnauthorized());

        var session = loginSession(studentLogin, studentPass);
        mvc.perform(patch(ACCOUNT + "/profile").session(session).header(CSRF, csrf(session))
                        .contentType("application/json")
                        .content(json.writeValueAsBytes(Map.of(
                                "displayName", "林研习",
                                "bio", "每天深入理解一节操作系统核心原理",
                                "avatarPreset", "preset:teal",
                                "learningGoal", "EXAM_408",
                                "dailyTargetMinutes", 90,
                                "aiAnswerStyle", "RIGOROUS"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.displayName").value("林研习"))
                .andExpect(jsonPath("$.data.bio").value("每天深入理解一节操作系统核心原理"))
                .andExpect(jsonPath("$.data.avatarPreset").value("preset:teal"))
                .andExpect(jsonPath("$.data.learningGoal").value("EXAM_408"))
                .andExpect(jsonPath("$.data.dailyTargetMinutes").value(90))
                .andExpect(jsonPath("$.data.aiAnswerStyle").value("RIGOROUS"));

        sqlSession.clearCache();
        mvc.perform(get(AUTH + "/me").session(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.displayName").value("林研习"))
                .andExpect(jsonPath("$.data.aiAnswerStyle").value("RIGOROUS"));

        // 零宽不可见字符昵称必须被拒绝，不能静默存为空白展示
        mvc.perform(patch(ACCOUNT + "/profile").session(session).header(CSRF, csrf(session))
                        .contentType("application/json")
                        .content(json.writeValueAsBytes(Map.of("displayName", "\u200b\u200b"))))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("INVALID_DISPLAY_NAME"));
    }

    /** 验证自定义头像魔数/体积校验、安全输出头以及删除恢复默认。 */
    @Test
    void uploadsValidAvatarAndRejectsFakeImagePayload() throws Exception {
        var session = loginSession(studentLogin, studentPass);

        var fakePng = new MockMultipartFile("file", "evil.png", "image/png",
                "<script>alert(1)</script>".getBytes(StandardCharsets.UTF_8));
        mvc.perform(multipart(ACCOUNT + "/avatar").file(fakePng).session(session).header(CSRF, csrf(session)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("INVALID_AVATAR_FILE"));

        var validPng = new MockMultipartFile("file", "avatar.png", "image/png", MINIMAL_PNG);
        MvcResult uploaded = mvc.perform(multipart(ACCOUNT + "/avatar").file(validPng)
                        .session(session).header(CSRF, csrf(session)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.avatarUrl").isString())
                .andReturn();
        String savedKey = db.queryForObject("SELECT avatar_key FROM app_user WHERE login_name = ?", String.class, studentLogin);
        assertThat(savedKey).endsWith(".png");
        Path avatarPath = Paths.get(properties.getStorage().getDataRoot())
                .resolve("raw").resolve("avatars").resolve(savedKey).toAbsolutePath().normalize();
        cleanupFiles.add(avatarPath);
        assertThat(Files.isRegularFile(avatarPath)).isTrue();

        mvc.perform(get(ACCOUNT + "/avatar").session(session))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Content-Security-Policy", "default-src 'none'"))
                .andExpect(content().bytes(MINIMAL_PNG));

        assertThat(uploaded.getResponse().getStatus()).isEqualTo(200);
        sqlSession.clearCache();
        mvc.perform(delete(ACCOUNT + "/avatar").session(session).header(CSRF, csrf(session)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.avatarUrl").isEmpty())
                .andExpect(jsonPath("$.data.avatarPreset").isEmpty());
        mvc.perform(get(ACCOUNT + "/avatar").session(session)).andExpect(status().isNotFound());
    }

    /** 验证已登录用户绑定邮箱及冲突拦截，以及改密使其他会话下线但当前会话保持可用。 */
    @Test
    void bindsEmailAndPasswordChangeRevokesOtherSessionsOnly() throws Exception {
        String otherEmail = "taken-" + UUID.randomUUID() + "@example.test";
        db.update("INSERT INTO app_user(login_name, email, email_verified_at, display_name, role, password_hash) VALUES (?, ?, UTC_TIMESTAMP(3), '已有邮箱同学', 'STUDENT', ?)",
                "taken-" + UUID.randomUUID(), otherEmail, encoder.encode(studentPass));

        var session1 = loginSession(studentLogin, studentPass);
        var session2 = loginSession(studentLogin, studentPass);
        String newEmail = "bind-" + UUID.randomUUID() + "@example.test";

        mvc.perform(post(ACCOUNT + "/email/code").session(session1).header(CSRF, csrf(session1))
                        .contentType("application/json")
                        .content(json.writeValueAsBytes(Map.of("email", newEmail))))
                .andExpect(status().isNoContent());
        String bindCode = lastCode();

        mvc.perform(post(ACCOUNT + "/email/bind").session(session1).header(CSRF, csrf(session1))
                        .contentType("application/json")
                        .content(json.writeValueAsBytes(Map.of("email", newEmail, "code", bindCode))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.email").value(newEmail))
                .andExpect(jsonPath("$.data.emailVerified").value(true));

        // 绑定后可直接用新邮箱登录
        loginSession(newEmail, studentPass);

        // 原密码错误被拒
        mvc.perform(post(ACCOUNT + "/password").session(session1).header(CSRF, csrf(session1))
                        .contentType("application/json")
                        .content(json.writeValueAsBytes(Map.of("currentPassword", "WrongPass1", "newPassword", "UpdatedPass99"))))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("CURRENT_PASSWORD_INCORRECT"));

        // 修改密码成功：session2 应被吊销，而当前 session1 仍保持登录有效
        mvc.perform(post(ACCOUNT + "/password").session(session1).header(CSRF, csrf(session1))
                        .contentType("application/json")
                        .content(json.writeValueAsBytes(Map.of("currentPassword", studentPass, "newPassword", "UpdatedPass99"))))
                .andExpect(status().isNoContent());

        sqlSession.clearCache();
        mvc.perform(get(ACCOUNT + "/profile").session(session1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.email").value(newEmail));
        mvc.perform(get(AUTH + "/me").session(session2)).andExpect(status().isUnauthorized());
    }

    /** 验证管理员用户列表、学生账号停用踢线与保护管理员账号规则。 */
    @Test
    void adminListsUsersAndTogglesStudentStatusSafely() throws Exception {
        var stuSession = loginSession(studentLogin, studentPass);
        mvc.perform(get(ADMIN_USERS).session(stuSession)).andExpect(status().isForbidden());

        var adminSession = loginSession(adminLogin, adminPass);
        mvc.perform(get(ADMIN_USERS).session(adminSession).param("page", "0").param("size", "-10"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("INVALID_FILTER"));
        mvc.perform(get(ADMIN_USERS).session(adminSession).param("keyword", studentLogin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.items[0].loginName").value(studentLogin))
                .andExpect(jsonPath("$.data.items[0].passwordHash").doesNotExist());

        long studentId = db.queryForObject("SELECT id FROM app_user WHERE login_name = ?", Long.class, studentLogin);
        long adminId = db.queryForObject("SELECT id FROM app_user WHERE login_name = ?", Long.class, adminLogin);

        mvc.perform(patch(ADMIN_USERS + "/" + adminId + "/status").session(adminSession).header(CSRF, csrf(adminSession))
                        .contentType("application/json")
                        .content(json.writeValueAsBytes(Map.of("accountStatus", "DISABLED"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ADMIN_ACCOUNT_PROTECTED"));

        mvc.perform(patch(ADMIN_USERS + "/" + studentId + "/status").session(adminSession).header(CSRF, csrf(adminSession))
                        .contentType("application/json")
                        .content(json.writeValueAsBytes(Map.of("accountStatus", "DISABLED"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.accountStatus").value("DISABLED"));

        sqlSession.clearCache();
        mvc.perform(get(AUTH + "/me").session(stuSession)).andExpect(status().isUnauthorized());
    }

    /** 执行登录并返回已建立认证上下文的测试会话。 */
    private MockHttpSession loginSession(String identifier, String password) throws Exception {
        var session = new MockHttpSession();
        mvc.perform(post(AUTH + "/login").session(session).header(CSRF, csrf(session))
                        .contentType("application/json")
                        .content(json.writeValueAsBytes(Map.of("loginName", identifier, "password", password))))
                .andExpect(status().isOk());
        return session;
    }

    /** 拉取当前测试会话对应的 CSRF 令牌。 */
    private String csrf(MockHttpSession session) throws Exception {
        var res = mvc.perform(get(AUTH + "/csrf").session(session)).andExpect(status().isOk()).andReturn();
        return json.readTree(res.getResponse().getContentAsByteArray()).at("/data/csrfToken").asString();
    }

    /** 从模拟邮件发送器最后一条发送记录中提取 6 位数字验证码。 */
    private String lastCode() {
        var messages = mockingDetails(mail).getInvocations().stream()
                .flatMap(invocation -> java.util.Arrays.stream(invocation.getArguments()))
                .filter(SimpleMailMessage.class::isInstance)
                .map(SimpleMailMessage.class::cast)
                .toList();
        var matcher = CODE.matcher(messages.get(messages.size() - 1).getText());
        assertThat(matcher.find()).isTrue();
        return matcher.group(1);
    }
}

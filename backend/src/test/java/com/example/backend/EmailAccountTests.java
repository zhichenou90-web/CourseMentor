package com.example.backend;

import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 验证邮箱注册、密码重置、验证码限频及会话失效行为。 */
@SpringBootTest(properties = {
        "app.account-mail.enabled=true",
        "app.account-mail.secret=only-for-transactional-test-7fd71c3ccd3b"
})
@AutoConfigureMockMvc
@Transactional
class EmailAccountTests {
    private static final String AUTH = "/api/v1/auth";
    private static final String PASSWORD = "original-pass-123";
    private static final String NEW_PASSWORD = "replaced-pass-456";
    private static final Pattern CODE = Pattern.compile("验证码：([0-9]{6})");

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    @Autowired SqlSessionTemplate sqlSession;
    @MockitoBean JavaMailSender mail;
    private final String email = UUID.randomUUID() + "@example.test";

    /** 核对邮箱注册角色、注册自动登录、邮箱登录及重置后旧会话失效。 */
    @Test
    void registersStudentAndResetRevokesExistingSessions() throws Exception {
        var signUp = new MockHttpSession();
        send(signUp, email, "REGISTER").andExpect(status().isNoContent());
        String code = lastCode();
        register(new MockHttpSession(), code).andExpect(status().isUnprocessableEntity());
        register(signUp, code)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.role").value("STUDENT"))
                .andExpect(jsonPath("$.data.emailVerified").value(true));
        mvc.perform(get(AUTH + "/me").session(signUp))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.displayName").value("验证学生"));
        // 已核销的注册验证码不得重复使用
        var secondSignUp = new MockHttpSession();
        register(secondSignUp, code).andExpect(status().isUnprocessableEntity());
        assertThat(db.queryForObject("SELECT role FROM app_user WHERE email=?", String.class, email)).isEqualTo("STUDENT");
        assertThat(db.queryForObject("SELECT email_verified_at IS NOT NULL FROM app_user WHERE email=?", Boolean.class, email)).isTrue();

        var oldSession = new MockHttpSession();
        login(oldSession, email.toUpperCase(Locale.ROOT), PASSWORD)
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.role").value("STUDENT"));
        var reset = new MockHttpSession();
        send(reset, email, "RESET_PASSWORD").andExpect(status().isNoContent());
        String resetCode = lastCode();
        write("/password/reset", reset, Map.of("email", email, "code", resetCode, "password", NEW_PASSWORD))
                .andExpect(status().isNoContent());

        // 测试请求共享回滚事务，清除该事务中缓存的登录查询。
        sqlSession.clearCache();
        mvc.perform(get(AUTH + "/me").session(oldSession)).andExpect(status().isUnauthorized());
        login(new MockHttpSession(), email, PASSWORD).andExpect(status().isUnauthorized());
        login(new MockHttpSession(), email, NEW_PASSWORD).andExpect(status().isOk());
    }

    /** 验证邮箱验证码快捷登录全流程及未注册邮箱隔离保护。 */
    @Test
    void emailCodeLoginSucceedsForVerifiedUserAndRejectsUnregistered() throws Exception {
        String unknownEmail = "unknown-" + UUID.randomUUID() + "@example.test";
        var unknownSession = new MockHttpSession();
        send(unknownSession, unknownEmail, "LOGIN").andExpect(status().isNoContent());
        verifyNoInteractions(mail);
        write("/login/email-code", unknownSession, Map.of("email", unknownEmail, "code", "123456"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("INVALID_EMAIL_CODE"));

        // 完成注册后再用新会话走邮箱验证码登录
        var regSession = new MockHttpSession();
        send(regSession, email, "REGISTER").andExpect(status().isNoContent());
        register(regSession, lastCode()).andExpect(status().isOk());

        var codeLoginSession = new MockHttpSession();
        send(codeLoginSession, email, "LOGIN").andExpect(status().isNoContent());
        String loginCode = lastCode();
        write("/login/email-code", codeLoginSession, Map.of("email", email.toUpperCase(Locale.ROOT), "code", loginCode))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.email").value(email))
                .andExpect(jsonPath("$.data.role").value("STUDENT"));
        mvc.perform(get(AUTH + "/me").session(codeLoginSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.emailVerified").value(true));
    }

    /** 验证不符合 8 位含字母与数字强度的弱密码会被服务端拒绝。 */
    @Test
    void rejectsWeakPasswordWithoutLettersAndDigits() throws Exception {
        var signUp = new MockHttpSession();
        send(signUp, email, "REGISTER").andExpect(status().isNoContent());
        String code = lastCode();
        write("/register", signUp, Map.of("email", email, "code", code, "displayName", "弱密码测试", "password", "onlyletters"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("INVALID_PASSWORD_POLICY"));
        assertThat(db.queryForObject("SELECT COUNT(*) FROM app_user WHERE email=?", Integer.class, email)).isZero();
    }

    /** 验证重复发送限制以及错误次数耗尽后的验证码拒绝行为。 */
    @Test
    void rateLimitsResendsAndDisablesChallengeAfterFiveMisses() throws Exception {
        var session = new MockHttpSession();
        send(session, email, "REGISTER").andExpect(status().isNoContent());
        send(session, email, "REGISTER").andExpect(status().isTooManyRequests());
        String valid = lastCode();
        String wrong = "000000".equals(valid) ? "111111" : "000000";
        for (int i = 0; i < 5; i++) {
            register(session, wrong).andExpect(jsonPath("$.code").value("INVALID_EMAIL_CODE"));
        }
        register(session, valid).andExpect(status().isUnprocessableEntity());
        assertThat(db.queryForObject("SELECT attempts FROM email_verification WHERE email=?", Integer.class, email))
                .isEqualTo(5);
    }

    /** 验证未注册邮箱走统一响应，并确认本次请求未发送邮件。 */
    @Test
    void resetCodeForUnknownAddressUsesSameResponseAndSendsNoMail() throws Exception {
        var session = new MockHttpSession();
        mvc.perform(post(AUTH + "/email/code").session(session).contentType("application/json")
                        .content(json.writeValueAsBytes(Map.of("email", email, "purpose", "RESET_PASSWORD"))))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("CSRF_REJECTED"));
        send(session, email, "RESET_PASSWORD").andExpect(status().isNoContent());
        verifyNoInteractions(mail);
    }

    /** 验证已过期验证码不能创建账号。 */
    @Test
    void expiredCodeCannotCreateAnAccount() throws Exception {
        var session = new MockHttpSession();
        send(session, email, "REGISTER").andExpect(status().isNoContent());
        db.update("UPDATE email_verification SET expires_at = '2000-01-01' WHERE email = ?", email);
        register(session, lastCode()).andExpect(status().isUnprocessableEntity());
        assertThat(db.queryForObject("SELECT COUNT(*) FROM app_user WHERE email=?", Integer.class, email)).isZero();
    }

    /** 向邮件验证码接口提交指定用途的请求。 */
    private ResultActions send(MockHttpSession session, String address, String purpose) throws Exception {
        return write("/email/code", session, Map.of("email", address, "purpose", purpose));
    }

    /** 提交注册数据，并用额外角色字段验证服务端固定创建学生。 */
    private ResultActions register(MockHttpSession session, String code) throws Exception {
        return write("/register", session, Map.of("email", email, "code", code, "displayName", "验证学生",
                "password", PASSWORD, "role", "ADMIN"));
    }

    /** 使用测试邮箱或平台账号向登录接口提交凭据。 */
    private ResultActions login(MockHttpSession session, String identifier, String password) throws Exception {
        return write("/login", session, Map.of("loginName", identifier, "password", password));
    }

    /** 在测试浏览器会话中取得 CSRF 令牌后提交账号请求。 */
    private ResultActions write(String path, MockHttpSession session, Object body) throws Exception {
        var response = mvc.perform(get(AUTH + "/csrf").session(session)).andExpect(status().isOk()).andReturn();
        String token = json.readTree(response.getResponse().getContentAsByteArray()).at("/data/csrfToken").asString();
        return mvc.perform(post(AUTH + path).session(session).header("X-CSRF-Token", token)
                .contentType("application/json").content(json.writeValueAsBytes(body)));
    }

    /** 从测试邮件发送器最后收到的消息中提取验证码。 */
    private String lastCode() {
        var messages = mockingDetails(mail).getInvocations().stream()
                .flatMap(invocation -> java.util.Arrays.stream(invocation.getArguments()))
                .filter(SimpleMailMessage.class::isInstance).map(SimpleMailMessage.class::cast).toList();
        var matcher = CODE.matcher(messages.get(messages.size() - 1).getText());
        assertThat(matcher.find()).isTrue();
        return matcher.group(1);
    }
}

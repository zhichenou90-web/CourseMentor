package com.example.backend;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 验证浏览器会话的认证、角色权限及内部服务边界。 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
@Import(BrowserAuthTests.Probe.class)
class BrowserAuthTests {
    private static final String AUTH = "/api/v1/auth";
    private static final String ADMIN = "/api/v1/admin/auth-test";
    private static final String CSRF = "X-CSRF-Token";
    private final String password = UUID.randomUUID().toString();
    private final String name = "test-" + UUID.randomUUID();
    private final MockHttpSession session = new MockHttpSession();

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired PasswordEncoder encoder;
    @Autowired org.mybatis.spring.SqlSessionTemplate sqlSession;
    @Autowired ObjectMapper json;

    /** 提供仅用于测试管理员权限的探测控制器。 */
    @RestController
    static class Probe {
        /** 返回管理端授权成功的测试标记。 */
        @GetMapping(ADMIN)
        String adminOnly() {
            return "ok";
        }
    }

    /** 在回滚事务中创建独立的学生账号。 */
    @BeforeEach
    void prepare() {
        db.update("INSERT INTO app_user(login_name, display_name, role, password_hash) VALUES (?, ?, ?, ?)",
                name, "测试学生", "STUDENT", encoder.encode(password));
    }

    /** 取得当前测试会话的 CSRF 令牌并校验缓存响应头。 */
    private String csrf() throws Exception {
        var response = mvc.perform(get(AUTH + "/csrf").session(session))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray()).at("/data/csrfToken").asString();
    }

    /** 向登录接口提交测试账号、密码和 CSRF 令牌。 */
    private ResultActions login(String token, String pass) throws Exception {
        return mvc.perform(post(AUTH + "/login").session(session).header(CSRF, token)
                .contentType("application/json")
                .content(json.writeValueAsBytes(Map.of("loginName", name, "password", pass))));
    }

    /** 验证登录轮换会话与令牌，并验证退出后会话失效。 */
    @Test
    void loginRotatesSessionAndTokenAndLogoutInvalidatesSession() throws Exception {
        String oldToken = csrf();
        String oldId = session.getId();
        login(oldToken, password).andExpect(status().isOk()).andExpect(jsonPath("$.data.userId").isString())
                .andExpect(jsonPath("$.data.role").value("STUDENT"));
        assertThat(session.getId()).isNotEqualTo(oldId);
        mvc.perform(get(AUTH + "/me").session(session)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.displayName").value("测试学生"));
        mvc.perform(post(AUTH + "/logout").session(session).header(CSRF, oldToken))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("CSRF_REJECTED"));
        mvc.perform(post(AUTH + "/logout").session(session).header(CSRF, csrf()))
                .andExpect(status().isNoContent());
        assertThat(session.isInvalid()).isTrue();
        mvc.perform(get(AUTH + "/me")).andExpect(status().isUnauthorized());
    }

    /** 验证登录要求有效的 CSRF 令牌、密码和可用账号。 */
    @Test
    void loginRequiresCsrfAndValidCredentials() throws Exception {
        mvc.perform(post(AUTH + "/login").session(session)).andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.code").value("CSRF_REJECTED"));
        login(csrf(), "错误密码").andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("LOGIN_FAILED"));
        db.update("UPDATE app_user SET account_status='DISABLED' WHERE login_name=?", name);
        login(csrf(), password).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("LOGIN_FAILED"));
        mvc.perform(get(AUTH + "/me").session(session)).andExpect(status().isUnauthorized());
    }

    /** 验证学生无法访问管理员接口，账号停用后会话失效。 */
    @Test
    void studentCannotAccessAdminAndDisabledSessionLosesAccess() throws Exception {
        login(csrf(), password).andExpect(status().isOk());
        mvc.perform(get(ADMIN).session(session)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ROLE_FORBIDDEN"));
        db.update("UPDATE app_user SET account_status='DISABLED' WHERE login_name=?", name);
        // MockMvc 请求共享回滚事务。用 JDBC 改夹具后清除该事务的 MyBatis 一级缓存。
        sqlSession.clearCache();
        mvc.perform(get(AUTH + "/me").session(session)).andExpect(status().isUnauthorized());
        assertThat(session.isInvalid()).isTrue();
    }

    /** 验证管理员可访问管理接口，但用户会话无法取得内部服务权限。 */
    @Test
    void adminCanUseAdminAreaAndBrowserSessionDoesNotAuthorizeInternalAccess() throws Exception {
        db.update("UPDATE app_user SET role='ADMIN' WHERE login_name=?", name);
        login(csrf(), password).andExpect(status().isOk());
        mvc.perform(get(ADMIN).session(session)).andExpect(status().isOk());
        mvc.perform(get("/internal/v1/health").session(session)).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INTERNAL_AUTH_REQUIRED"));
    }
}

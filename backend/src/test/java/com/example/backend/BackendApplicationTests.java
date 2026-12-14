package com.example.backend;

import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.example.backend.config.AppProperties;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 验证业务后端基础启动、数据库连通与内部服务鉴权。 */
@SpringBootTest
@AutoConfigureMockMvc
class BackendApplicationTests {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private MybatisPlusInterceptor mybatisPlusInterceptor;

    @Autowired
    private AppProperties appProperties;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private ObjectMapper objectMapper;

    /** 验证 Spring 上下文和 MyBatis-Plus 分页组件完成注册。 */
    @Test
    void contextLoadsAndMyBatisPlusRegistered() {
        assertThat(mybatisPlusInterceptor).isNotNull();
        assertThat(mybatisPlusInterceptor.getInterceptors()).isNotEmpty();
    }

    /** 核对匿名调用公开健康接口时仅返回脱敏状态，不泄露库名、表数或存储细节。 */
    @Test
    void publicHealthChecksDatabaseAndReturnsRequestId() throws Exception {
        mockMvc.perform(get("/api/v1/health")
                        .param("checkAi", "false")
                        .header("X-Request-Id", "req-test-health-001"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Request-Id", "req-test-health-001"))
                .andExpect(jsonPath("$.requestId").value("req-test-health-001"))
                .andExpect(jsonPath("$.data.status").value("UP"))
                .andExpect(jsonPath("$.data.database.status").value("UP"))
                .andExpect(jsonPath("$.data.database.schema").doesNotExist())
                .andExpect(jsonPath("$.data.database.tableCount").doesNotExist())
                .andExpect(jsonPath("$.data.storage").doesNotExist());
    }

    /** 核对管理员登录后调用公开健康接口可读取完整库名与表数诊断信息。 */
    @Test
    @Transactional
    void adminHealthIncludesSchemaAndStorageDetails() throws Exception {
        String login = "health-admin-" + UUID.randomUUID();
        String pwd = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "INSERT INTO app_user(login_name, display_name, role, password_hash) VALUES (?, ?, 'ADMIN', ?)",
                login, "管理员", passwordEncoder.encode(pwd));
        MockHttpSession session = new MockHttpSession();
        String csrfRes = mockMvc.perform(get("/api/v1/auth/csrf").session(session))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String csrfToken = objectMapper.readTree(csrfRes).at("/data/csrfToken").asString();
        mockMvc.perform(post("/api/v1/auth/login").session(session).header("X-CSRF-Token", csrfToken)
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsBytes(Map.of("loginName", login, "password", pwd))))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/health").session(session).param("checkAi", "false"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("UP"))
                .andExpect(jsonPath("$.data.database.status").value("UP"))
                .andExpect(jsonPath("$.data.database.schema").value("course_mentor"))
                .andExpect(jsonPath("$.data.database.tableCount").value(25))
                .andExpect(jsonPath("$.data.storage.rawExists").isBoolean());
    }

    /** 验证内部接口缺少凭据时返回标准未认证错误。 */
    @Test
    void internalHealthRejectsMissingTokenWithProblemJson() throws Exception {
        mockMvc.perform(get("/internal/v1/health"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.code").value("INTERNAL_AUTH_REQUIRED"))
                .andExpect(jsonPath("$.type").value("urn:learning:problem:internal-auth-failed"));
    }

    /** 验证有效服务凭据可通过内部接口鉴权。 */
    @Test
    void internalHealthAcceptsValidServiceToken() throws Exception {
        mockMvc.perform(get("/internal/v1/health")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + appProperties.getInternalAuth().getInboundToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("UP"));
    }
}

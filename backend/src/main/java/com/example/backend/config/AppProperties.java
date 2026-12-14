package com.example.backend.config;

import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.util.StringUtils;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 集中管理本地目录、AI 服务连接与内部服务鉴权配置。
 */
@ConfigurationProperties(prefix = "app")
public class AppProperties {

    private Storage storage = new Storage();
    private Ai ai = new Ai();
    private InternalAuth internalAuth = new InternalAuth();
    private RateLimit rateLimit = new RateLimit();

    private final Environment environment;

    /** 接收用于校验数据源配置的 Spring 环境。 */
    @Autowired
    public AppProperties(Environment environment) {
        this.environment = environment;
    }

    /** 启动时校验数据库凭据和两枚独立的内部服务凭据。 */
    @PostConstruct
    void validateLocalConfiguration() {
        if (!StringUtils.hasText(environment.getProperty("spring.datasource.username"))
                || !StringUtils.hasText(environment.getProperty("spring.datasource.password"))) {
            throw new IllegalStateException("请在后端环境中配置 DB_USERNAME 和 DB_PASSWORD");
        }
        if (!StringUtils.hasText(ai.outboundToken) || !StringUtils.hasText(internalAuth.inboundToken)
                || ai.outboundToken.equals(internalAuth.inboundToken)) {
            throw new IllegalStateException("请配置两枚不同的内部服务凭证");
        }
    }

    /** 返回本地数据目录配置。 */
    public Storage getStorage() {
        return storage;
    }

    /** 绑定本地数据目录配置。 */
    public void setStorage(Storage storage) {
        this.storage = storage;
    }

    /** 返回 FastAPI 调用配置。 */
    public Ai getAi() {
        return ai;
    }

    /** 绑定 FastAPI 调用配置。 */
    public void setAi(Ai ai) {
        this.ai = ai;
    }

    /** 返回入站服务鉴权配置。 */
    public InternalAuth getInternalAuth() {
        return internalAuth;
    }

    /** 绑定入站服务鉴权配置。 */
    public void setInternalAuth(InternalAuth internalAuth) {
        this.internalAuth = internalAuth;
    }

    /** 返回登录与 AI 请求的限流及并发控制配置。 */
    public RateLimit getRateLimit() {
        return rateLimit;
    }

    /** 绑定登录与 AI 请求的限流及并发控制配置。 */
    public void setRateLimit(RateLimit rateLimit) {
        this.rateLimit = rateLimit;
    }

    /** 本地资料和向量索引的根目录配置。 */
    public static class Storage {
        private String dataRoot = "../data";

        /** 返回本地数据根目录。 */
        public String getDataRoot() {
            return dataRoot;
        }

        /** 设置本地数据根目录。 */
        public void setDataRoot(String dataRoot) {
            this.dataRoot = dataRoot;
        }
    }

    /** Spring Boot 调用 FastAPI 的地址、凭据和超时配置。 */
    public static class Ai {
        private String baseUrl = "http://127.0.0.1:8001";
        private String outboundToken;
        private int connectTimeoutMs = 3000;
        private int readTimeoutMs = 10000;
        private int executionReadTimeoutMs = 30000;
        private int streamIdleTimeoutMs = 45000;
        private int streamTotalTimeoutMs = 90000;

        /** 返回 FastAPI 基础地址。 */
        public String getBaseUrl() {
            return baseUrl;
        }

        /** 设置 FastAPI 基础地址。 */
        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
        }

        /** 返回 Spring Boot 调用 FastAPI 时使用的出站凭据。 */
        public String getOutboundToken() {
            return outboundToken;
        }

        /** 设置 Spring Boot 调用 FastAPI 时使用的出站凭据。 */
        public void setOutboundToken(String outboundToken) {
            this.outboundToken = outboundToken;
        }

        /** 返回连接超时，单位为毫秒。 */
        public int getConnectTimeoutMs() {
            return connectTimeoutMs;
        }

        /** 设置连接超时，单位为毫秒。 */
        public void setConnectTimeoutMs(int connectTimeoutMs) {
            this.connectTimeoutMs = connectTimeoutMs;
        }

        /** 返回读取超时，单位为毫秒。 */
        public int getReadTimeoutMs() {
            return readTimeoutMs;
        }

        /** 设置读取超时，单位为毫秒。 */
        public void setReadTimeoutMs(int readTimeoutMs) {
            this.readTimeoutMs = readTimeoutMs;
        }

        /** 返回在线 RAG 与 Agent 同步执行的读取超时，单位为毫秒。 */
        public int getExecutionReadTimeoutMs() {
            return executionReadTimeoutMs;
        }

        /** 设置在线 RAG 与 Agent 同步执行的读取超时，单位为毫秒。 */
        public void setExecutionReadTimeoutMs(int executionReadTimeoutMs) {
            this.executionReadTimeoutMs = executionReadTimeoutMs;
        }

        /** 返回 SSE 流式输出期间响应正文允许的最大单段空闲等待时长，单位为毫秒。 */
        public int getStreamIdleTimeoutMs() {
            return streamIdleTimeoutMs;
        }

        /** 设置 SSE 流式输出期间响应正文允许的最大单段空闲等待时长，单位为毫秒。 */
        public void setStreamIdleTimeoutMs(int streamIdleTimeoutMs) {
            this.streamIdleTimeoutMs = streamIdleTimeoutMs;
        }

        /** 返回 SSE 流式输出整轮读取的累计最大允许时长，单位为毫秒。 */
        public int getStreamTotalTimeoutMs() {
            return streamTotalTimeoutMs;
        }

        /** 设置 SSE 流式输出整轮读取的累计最大允许时长，单位为毫秒。 */
        public void setStreamTotalTimeoutMs(int streamTotalTimeoutMs) {
            this.streamTotalTimeoutMs = streamTotalTimeoutMs;
        }
    }

    /** FastAPI 调用 Spring Boot 时的入站认证配置。 */
    public static class InternalAuth {
        private String inboundToken;

        /** 返回 FastAPI 调用本服务所需的入站凭据。 */
        public String getInboundToken() {
            return inboundToken;
        }

        /** 设置 FastAPI 调用本服务所需的入站凭据。 */
        public void setInboundToken(String inboundToken) {
            this.inboundToken = inboundToken;
        }
    }

    /** 登录防爆破与 AI 流量配额及并发上限配置。 */
    public static class RateLimit {
        private int loginAccountMaxAttempts = 10;
        private int loginIpMaxAttempts = 30;
        private int loginWindowSeconds = 300;
        private int aiUserMaxRequests = 20;
        private int aiUserWindowSeconds = 60;
        private int aiMaxConcurrent = 12;
        private int aiStreamPoolSize = 16;

        /** 返回单账号登录失败窗口上限。 */
        public int getLoginAccountMaxAttempts() {
            return loginAccountMaxAttempts;
        }

        /** 设置单账号登录失败窗口上限。 */
        public void setLoginAccountMaxAttempts(int loginAccountMaxAttempts) {
            this.loginAccountMaxAttempts = loginAccountMaxAttempts;
        }

        /** 返回单来源地址登录失败窗口上限。 */
        public int getLoginIpMaxAttempts() {
            return loginIpMaxAttempts;
        }

        /** 设置单来源地址登录失败窗口上限。 */
        public void setLoginIpMaxAttempts(int loginIpMaxAttempts) {
            this.loginIpMaxAttempts = loginIpMaxAttempts;
        }

        /** 返回登录限流滑动时间窗口（秒）。 */
        public int getLoginWindowSeconds() {
            return loginWindowSeconds;
        }

        /** 设置登录限流滑动时间窗口（秒）。 */
        public void setLoginWindowSeconds(int loginWindowSeconds) {
            this.loginWindowSeconds = loginWindowSeconds;
        }

        /** 返回单用户 AI 请求时间窗配额上限。 */
        public int getAiUserMaxRequests() {
            return aiUserMaxRequests;
        }

        /** 设置单用户 AI 请求时间窗配额上限。 */
        public void setAiUserMaxRequests(int aiUserMaxRequests) {
            this.aiUserMaxRequests = aiUserMaxRequests;
        }

        /** 返回 AI 用户配额滑动时间窗口（秒）。 */
        public int getAiUserWindowSeconds() {
            return aiUserWindowSeconds;
        }

        /** 设置 AI 用户配额滑动时间窗口（秒）。 */
        public void setAiUserWindowSeconds(int aiUserWindowSeconds) {
            this.aiUserWindowSeconds = aiUserWindowSeconds;
        }

        /** 返回全局同时处理上游 AI 的最大并发许可数。 */
        public int getAiMaxConcurrent() {
            return aiMaxConcurrent;
        }

        /** 设置全局同时处理上游 AI 的最大并发许可数。 */
        public void setAiMaxConcurrent(int aiMaxConcurrent) {
            this.aiMaxConcurrent = aiMaxConcurrent;
        }

        /** 返回流式 SSE 异步输出专用线程池上限。 */
        public int getAiStreamPoolSize() {
            return aiStreamPoolSize;
        }

        /** 设置流式 SSE 异步输出专用线程池上限。 */
        public void setAiStreamPoolSize(int aiStreamPoolSize) {
            this.aiStreamPoolSize = aiStreamPoolSize;
        }
    }
}

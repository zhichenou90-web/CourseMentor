package com.example.backend.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.web.servlet.config.annotation.AsyncSupportConfigurer;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 配置用于流式 SSE 输出的有界异步线程池，避免流式拉流阻塞 Tomcat Servlet 主请求线程。
 */
@Configuration
public class AsyncStreamConfig implements WebMvcConfigurer {
    private static final long ASYNC_TIMEOUT_MS = 120_000L;

    private final AppProperties properties;

    /** 注入全局应用配置以读取流式线程池规模参数。 */
    public AsyncStreamConfig(AppProperties properties) {
        this.properties = properties;
    }

    /** 创建专用于 SSE StreamingResponseBody 的有界异步任务执行器。 */
    @Bean(name = "aiStreamTaskExecutor")
    public AsyncTaskExecutor aiStreamTaskExecutor() {
        int poolSize = Math.max(4, properties.getRateLimit().getAiStreamPoolSize());
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(Math.min(8, poolSize));
        executor.setMaxPoolSize(poolSize);
        executor.setQueueCapacity(64);
        executor.setThreadNamePrefix("ai-stream-");
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(10);
        executor.initialize();
        return executor;
    }

    /** 将 Spring MVC 异步请求执行器及超时时间绑定到专用流式线程池。 */
    @Override
    public void configureAsyncSupport(AsyncSupportConfigurer configurer) {
        configurer.setTaskExecutor(aiStreamTaskExecutor());
        configurer.setDefaultTimeout(ASYNC_TIMEOUT_MS);
    }
}

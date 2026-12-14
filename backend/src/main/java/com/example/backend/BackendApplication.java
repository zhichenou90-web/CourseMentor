package com.example.backend;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** CourseMentor 业务后端的 Spring Boot 启动入口。 */
@SpringBootApplication
public class BackendApplication {

    /** 启动应用并加载 Web、数据库和业务模块配置。 */
    public static void main(String[] args) {
        SpringApplication.run(BackendApplication.class, args);
    }

}

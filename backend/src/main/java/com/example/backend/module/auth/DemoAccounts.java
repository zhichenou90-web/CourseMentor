package com.example.backend.module.auth;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** 在指定演示环境中预置管理员和学生账号。 */
@Component
@Profile("demo-accounts")
class DemoAccounts implements ApplicationRunner {
    private final JdbcTemplate db;
    private final PasswordEncoder encoder;
    private final Environment env;

    /** 接收数据库、密码编码器和演示密码配置来源。 */
    DemoAccounts(JdbcTemplate db, PasswordEncoder encoder, Environment env) {
        this.db = db;
        this.encoder = encoder;
        this.env = env;
    }

    /** 在同一事务内初始化三个演示账号。 */
    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        create("admin", "演示管理员", "ADMIN", "demo.admin-password");
        create("student-a", "学生甲", "STUDENT", "demo.student-a-password");
        create("student-b", "学生乙", "STUDENT", "demo.student-b-password");
    }

    /** 按配置创建演示账号，并保留已有同角色账号的密码。 */
    private void create(String login, String name, String role, String key) {
        var existing = db.queryForList("SELECT role FROM app_user WHERE login_name = ?", String.class, login);
        if (!existing.isEmpty()) {
            if (!role.equals(existing.get(0))) {
                throw new IllegalStateException("演示登录名已被其他角色占用");
            }
            return;
        }
        String password = env.getRequiredProperty(key);
        if (password.isBlank()) {
            throw new IllegalStateException("演示密码不能为空");
        }
        db.update("INSERT INTO app_user(login_name, display_name, role, password_hash) VALUES (?, ?, ?, ?)",
                login, name, role, encoder.encode(password));
    }
}

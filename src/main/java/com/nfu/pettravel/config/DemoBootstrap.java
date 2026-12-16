package com.nfu.pettravel.config;

import com.nfu.pettravel.dto.UserRegisterDTO;
import com.nfu.pettravel.service.SysUserService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** 隔离演示库只初始化一次管理员，已有非管理员同名账户需要人工检查。 */
@Component
@ConditionalOnProperty(prefix = "pettravel.demo", name = "bootstrap", havingValue = "true")
class DemoBootstrap implements ApplicationRunner {
    private final JdbcTemplate jdbc;
    private final SysUserService users;
    private final String username;
    private final String password;

    DemoBootstrap(JdbcTemplate jdbc, SysUserService users,
                  @Value("${pettravel.demo.username}") String username,
                  @Value("${pettravel.demo.password}") String password) {
        this.jdbc = jdbc;
        this.users = users;
        this.username = username;
        this.password = password;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void run(ApplicationArguments args) {
        if (!username.matches("[A-Za-z][A-Za-z0-9_]{2,39}") || !password.matches("[!-~]{20,64}")) {
            throw new IllegalStateException("演示管理员配置格式不合法");
        }
        jdbc.queryForObject("SELECT id FROM operation_admin_guard WHERE id=1 FOR UPDATE", Integer.class);
        var existing = jdbc.queryForList("SELECT role_type FROM sys_user WHERE username=? AND is_deleted=0",
                Integer.class, username);
        if (!existing.isEmpty()) {
            if (existing.get(0) != 1) {
                throw new IllegalStateException("演示管理员名称已被普通账号占用");
            }
            return;
        }
        long id = users.register(new UserRegisterDTO(username, password, null));
        jdbc.update("UPDATE sys_user SET role_type=1,auth_version=auth_version+1 WHERE id=?", id);
    }
}

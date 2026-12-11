package com.nfu.pettravel.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 预约入口切换门禁，禁止在不匹配的索引状态下接收订单。
 *
 * @author Codex
 * @date 2026/12/11
 */
@Component
public class SessionBookingMode implements ApplicationRunner {
    private static final String ORIGINAL_INDEX = "uk_order_user_route_active";
    private static final List<String> SESSION_INDEXES =
            List.of("uk_order_legacy_route_active", "uk_order_session_pet_active");

    private final JdbcTemplate jdbc;
    private final Mode mode;
    private volatile boolean ready;

    public SessionBookingMode(JdbcTemplate jdbc,
                              @Value("${pettravel.sessions.booking-mode:LEGACY}") Mode mode) {
        this.jdbc = jdbc;
        this.mode = mode;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (mode == Mode.DISABLED) {
            return;
        }
        boolean mysql = Boolean.TRUE.equals(jdbc.execute((ConnectionCallback<Boolean>) connection ->
                "MySQL".equals(connection.getMetaData().getDatabaseProductName())));
        if (!mysql && mode == Mode.SESSION) {
            throw new IllegalStateException("场次预约需要经过切换迁移的 MySQL 数据库");
        }
        if (mysql) {
            List<String> uniqueIndexes = jdbc.queryForList("""
                    SELECT DISTINCT index_name
                    FROM information_schema.statistics
                    WHERE table_schema = DATABASE() AND table_name = 'appointment_order' AND non_unique = 0
                    """, String.class);
            boolean originalPresent = uniqueIndexes.contains(ORIGINAL_INDEX);
            if ((mode == Mode.LEGACY && !originalPresent)
                    || (mode == Mode.SESSION && (originalPresent || !uniqueIndexes.containsAll(SESSION_INDEXES)))) {
                throw new IllegalStateException("预约模式与数据库订单唯一约束不匹配");
            }
        }
        ready = true;
    }

    /**
     * @return 是否允许按旧路线创建订单
     */
    public boolean allowsLegacyBooking() {
        return ready && mode == Mode.LEGACY;
    }

    /**
     * @return 是否已完成场次切换并允许新预约
     */
    public boolean allowsSessionBooking() {
        return ready && mode == Mode.SESSION;
    }

    /** 部署期预约写入模式。 */
    public enum Mode {
        /** 路线级兼容期。 */
        LEGACY,
        /** 两类新预约均关闭，保留原有订单处理。 */
        DISABLED,
        /** 只接收场次新预约。 */
        SESSION
    }
}

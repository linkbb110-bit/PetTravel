package com.nfu.pettravel.config;

import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
class LocalHealthController {
    private final JdbcTemplate jdbc;
    private final StringRedisTemplate redis;

    LocalHealthController(JdbcTemplate jdbc, StringRedisTemplate redis) {
        this.jdbc = jdbc;
        this.redis = redis;
    }

    @GetMapping("/internal/ready")
    ResponseEntity<Map<String, String>> ready() {
        try {
            boolean ready = Integer.valueOf(1).equals(jdbc.queryForObject("SELECT 1", Integer.class))
                    && "PONG".equals(redis.execute((RedisCallback<String>) connection -> connection.ping()));
            return ResponseEntity.status(ready ? 200 : 503).cacheControl(CacheControl.noStore())
                    .body(Map.of("status", ready ? "UP" : "DOWN"));
        } catch (RuntimeException unavailable) {
            return ResponseEntity.status(503).cacheControl(CacheControl.noStore()).body(Map.of("status", "DOWN"));
        }
    }
}

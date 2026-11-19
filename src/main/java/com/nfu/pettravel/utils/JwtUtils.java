package com.nfu.pettravel.utils;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nfu.pettravel.enums.UserRole;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.AbstractDeserializer;
import io.jsonwebtoken.io.DeserializationException;
import io.jsonwebtoken.io.Deserializer;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.io.Reader;
import java.time.Duration;
import java.util.Date;
import java.util.Map;
import javax.crypto.SecretKey;

@Component
public class JwtUtils {
    private static final ObjectMapper JWT_JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    private static final Deserializer<Map<String, ?>> STRICT_JSON = new AbstractDeserializer<>() {
        @Override
        protected Map<String, ?> doDeserialize(Reader reader) throws Exception {
            Map<String, Object> values = JWT_JSON.readValue(reader, new TypeReference<>() { });
            // JJWT normalizes null claims away. Reject explicit null before it can become legacy zero.
            if (values.containsKey("auth_version") && values.get("auth_version") == null) {
                throw new DeserializationException("Invalid authentication version");
            }
            return values;
        }
    };
    private final SecretKey key;
    private final Duration expiration;

    public JwtUtils(
            @Value("${pettravel.jwt.secret}") String secret,
            @Value("${pettravel.jwt.expiration:7d}") Duration expiration) {
        if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalStateException("JWT_SECRET must contain at least 32 bytes");
        }
        this.key = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
        this.expiration = expiration;
    }

    public String generateToken(Long userId, String username, UserRole role) {
        return generateToken(userId, username, role, 0L);
    }

    public String generateToken(Long userId, String username, UserRole role, long authVersion) {
        if (authVersion < 0) {
            throw new IllegalArgumentException("Invalid authentication version");
        }
        Date issuedAt = new Date();
        return Jwts.builder()
                .subject(username)
                .claim("userId", userId)
                .claim("role", role.getCode())
                .claim("auth_version", authVersion)
                .issuedAt(issuedAt)
                .expiration(new Date(issuedAt.getTime() + expiration.toMillis()))
                .signWith(key)
                .compact();
    }

    public Claims parseToken(String token) {
        return Jwts.parser()
                .verifyWith(key)
                .json(STRICT_JSON)
                .build()
                .parseSignedClaims(token)
                .getPayload();
    }
}

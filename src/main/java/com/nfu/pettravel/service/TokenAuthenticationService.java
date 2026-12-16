package com.nfu.pettravel.service;

import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.entity.SysUser;
import com.nfu.pettravel.enums.UserRole;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.mapper.SysUserMapper;
import com.nfu.pettravel.utils.JwtUtils;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

import java.math.BigInteger;
import java.time.Instant;
import java.util.Date;

/** Shared, fail-closed identity policy for HTTP and administrator WebSocket traffic. */
@Service
public class TokenAuthenticationService {
    private final JwtUtils jwtUtils;
    private final SysUserMapper userMapper;

    public TokenAuthenticationService(JwtUtils jwtUtils, SysUserMapper userMapper) {
        this.jwtUtils = jwtUtils;
        this.userMapper = userMapper;
    }

    public AuthenticatedUser authenticate(String token) {
        final long userId;
        final long version;
        final Instant expiresAt;
        try {
            Claims claims = jwtUtils.parseToken(token);
            userId = integerClaim(claims.get("userId"));
            version = claims.containsKey("auth_version") ? integerClaim(claims.get("auth_version")) : 0;
            Date expiration = claims.getExpiration();
            if (userId <= 0 || expiration == null) {
                throw new IllegalArgumentException("Invalid identity");
            }
            expiresAt = expiration.toInstant();
        } catch (JwtException | IllegalArgumentException invalidToken) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        return validateCurrentUser(userId, version, expiresAt);
    }

    public AuthenticatedUser validateCurrentUser(long userId, long version, Instant expiresAt) {
        if (userId <= 0 || version < 0 || expiresAt == null || !expiresAt.isAfter(Instant.now())) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        SysUser user = requireEnabledUser(userId);
        if (user.getAuthVersion() == null || user.getAuthVersion() != version || user.getRoleType() == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        return new AuthenticatedUser(userId, user.getRoleType(), version, expiresAt);
    }

    /** Shared account-state check, also used before sensitive account writes. */
    public SysUser requireEnabledUser(long userId) {
        if (userId <= 0) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        final SysUser user;
        try {
            user = userMapper.selectById(userId);
        } catch (DataAccessException unavailable) {
            // Do not log query parameters, tokens or credentials, and never fall back to JWT roles.
            throw new BusinessException(ErrorCode.AUTHENTICATION_UNAVAILABLE);
        }
        if (user == null || !Integer.valueOf(0).equals(user.getIsDeleted())) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        if (!Integer.valueOf(1).equals(user.getStatus())) {
            throw new BusinessException(ErrorCode.USER_DISABLED);
        }
        return user;
    }

    private long integerClaim(Object value) {
        try {
            long result;
            if (value instanceof BigInteger integer) {
                result = integer.longValueExact();
            } else if (value instanceof Long || value instanceof Integer
                    || value instanceof Short || value instanceof Byte) {
                result = ((Number) value).longValue();
            } else {
                throw new IllegalArgumentException("Invalid numeric claim");
            }
            if (result < 0) {
                throw new IllegalArgumentException("Invalid numeric claim");
            }
            return result;
        } catch (ArithmeticException overflow) {
            throw new IllegalArgumentException("Invalid numeric claim");
        }
    }

    public record AuthenticatedUser(long userId, UserRole role, long authVersion, Instant expiresAt) { }
}

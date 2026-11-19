package com.nfu.pettravel.security;

import com.nfu.pettravel.dto.UserLoginDTO;
import com.nfu.pettravel.entity.SysUser;
import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.enums.UserRole;
import com.nfu.pettravel.utils.UserContext;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.mapper.SysUserMapper;
import com.nfu.pettravel.service.SysUserService;
import com.nfu.pettravel.service.TokenAuthenticationService;
import com.nfu.pettravel.utils.JwtUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.*;
import java.util.concurrent.*;

@SpringBootTest
class UserRevocationPersistenceTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired SysUserService users;
    @Autowired SysUserMapper mapper;
    @Autowired JwtUtils jwt;
    @Autowired TokenAuthenticationService authentication;
    @Autowired PasswordEncoder encoder;
    private static final LocalDateTime UPDATED = LocalDateTime.of(2026, 11, 18, 12, 0);

    @BeforeEach
    void prepareUsers() {
        jdbc.update("DELETE FROM sys_user");
        jdbc.update("""
                INSERT INTO sys_user(id,username,password,role_type,status,auth_version,create_time,update_time,is_deleted)
                VALUES(7,'alice',?,0,1,4,?,?,0)
                """, encoder.encode("old-password"), UPDATED, UPDATED);
        jdbc.update("""
                INSERT INTO sys_user(id,username,password,role_type,status,create_time,update_time,is_deleted)
                VALUES(9,'operator',?,1,1,?,?,0)
                """, encoder.encode("admin-password"), UPDATED, UPDATED);
    }

    @AfterEach
    void clearIdentity() {
        UserContext.removeUserId();
    }

    @Test
    void passwordChangeRevokesOldTokenAndAllowsNewLogin() {
        String old = jwt.generateToken(7L, "alice", UserRole.USER, 4);
        UserContext.setUser(7L, UserRole.USER);
        users.changePassword("old-password", "new-password");
        assertThat(version()).isEqualTo(5);
        assertThat(encoder.matches("new-password", mapper.selectById(7L).getPassword())).isTrue();
        assertError(() -> authentication.authenticate(old), ErrorCode.UNAUTHORIZED);
        UserLoginDTO request = new UserLoginDTO();
        request.setUsername("alice");
        request.setPassword("new-password");
        assertThat(authentication.authenticate(users.login(request)).authVersion()).isEqualTo(5);
    }

    @Test
    void wrongCurrentPasswordAndInvalidNewPasswordDoNotChangeAnything() {
        UserContext.setUser(7L, UserRole.USER);
        assertError(() -> users.changePassword("wrong-password", "new-password"), ErrorCode.INVALID_CREDENTIALS);
        assertError(() -> users.changePassword("old-password", "short"), ErrorCode.INVALID_ARGUMENT);
        assertError(() -> users.changePassword("old-password", "宠".repeat(30)), ErrorCode.INVALID_ARGUMENT);
        assertThat(version()).isEqualTo(4);
    }

    @Test
    void disablingUserReturns403AndReEnablingDoesNotReviveOldToken() {
        String old = jwt.generateToken(7L, "alice", UserRole.USER, 4);
        UserContext.setUser(9L, UserRole.ADMIN);
        assertThat(users.setUserEnabled(7L, false)).isTrue();
        assertThat(version()).isEqualTo(5);
        assertError(() -> authentication.authenticate(old), ErrorCode.USER_DISABLED);
        assertThat(users.setUserEnabled(7L, true)).isTrue();
        assertThat(version()).isEqualTo(6);
        assertError(() -> authentication.authenticate(old), ErrorCode.UNAUTHORIZED);
    }

    @Test
    void changingRoleRevokesOldAdminToken() {
        jdbc.update("UPDATE sys_user SET role_type=1 WHERE id=7");
        String old = jwt.generateToken(7L, "alice", UserRole.ADMIN, 4);
        UserContext.setUser(9L, UserRole.ADMIN);
        assertThat(users.changeUserRole(7L, UserRole.USER)).isTrue();
        assertThat(version()).isEqualTo(5);
        assertError(() -> authentication.authenticate(old), ErrorCode.UNAUTHORIZED);
        assertThat(mapper.selectById(7L).getRoleType()).isEqualTo(UserRole.USER);
    }

    @Test
    void unchangedRoleAndStatusAreIdempotent() {
        UserContext.setUser(9L, UserRole.ADMIN);
        assertThat(users.changeUserRole(7L, UserRole.USER)).isFalse();
        assertThat(users.setUserEnabled(7L, true)).isFalse();
        assertThat(version()).isEqualTo(4);
    }

    @Test
    void ordinaryProfileUpdateCannotResetVersionOrReviveVersionZeroToken() {
        String old = jwt.generateToken(7L, "alice", UserRole.USER);
        assertError(() -> authentication.authenticate(old), ErrorCode.UNAUTHORIZED);
        SysUser patch = new SysUser();
        patch.setId(7L);
        patch.setPhone("13800000000");
        assertThat(users.updateById(patch)).isTrue();
        assertThat(version()).isEqualTo(4);
        assertError(() -> authentication.authenticate(old), ErrorCode.UNAUTHORIZED);
    }

    @Test
    void normalUsersAndMissingIdentityCannotUseManagementWrites() {
        assertError(() -> users.setUserEnabled(7L, false), ErrorCode.UNAUTHORIZED);
        assertError(() -> users.changePassword("old-password", "new-password"), ErrorCode.UNAUTHORIZED);
        UserContext.setUser(7L, UserRole.USER);
        assertError(() -> users.changeUserRole(7L, UserRole.ADMIN), ErrorCode.FORBIDDEN);
        assertError(() -> users.setUserEnabled(9L, false), ErrorCode.FORBIDDEN);
        assertThat(version()).isEqualTo(4);
    }

    @Test
    void staleAdministratorContextCannotModifyOtherAccounts() {
        UserContext.setUser(7L, UserRole.ADMIN);
        assertError(() -> users.setUserEnabled(9L, false), ErrorCode.FORBIDDEN);
        assertThat(mapper.selectById(9L).getStatus()).isEqualTo(1);
    }

    @Test
    void concurrentPasswordCasHasExactlyOneWinnerAndOneVersionIncrement() throws Exception {
        String expected = mapper.selectById(7L).getPassword();
        String first = encoder.encode("first-password");
        String second = encoder.encode("second-password");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<Integer> a = pool.submit(() -> { start.await(); return mapper.updatePasswordAndRevoke(7L, expected, first); });
            Future<Integer> b = pool.submit(() -> { start.await(); return mapper.updatePasswordAndRevoke(7L, expected, second); });
            start.countDown();
            assertThat(a.get(10, TimeUnit.SECONDS) + b.get(10, TimeUnit.SECONDS)).isOne();
            assertThat(version()).isEqualTo(5);
        } finally {
            pool.shutdownNow();
        }
    }

    private Long version() {
        return jdbc.queryForObject("SELECT auth_version FROM sys_user WHERE id=7", Long.class);
    }

    private void assertError(org.assertj.core.api.ThrowableAssert.ThrowingCallable action, ErrorCode code) {
        assertThatThrownBy(action).isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.getErrorCode()).isEqualTo(code));
    }

    @Test
    void loginIssuesCurrentDatabaseVersionAndNewTokenIsUsable() {
        UserLoginDTO dto = new UserLoginDTO();
        dto.setUsername("alice");
        dto.setPassword("old-password");
        String token = users.login(dto);
        assertThat(jwt.parseToken(token).get("auth_version", Number.class).longValue()).isEqualTo(4);
        assertThat(authentication.authenticate(token).userId()).isEqualTo(7);
    }

    @Test
    void legacyPasswordUpgradeAtomicallyRevokesEarlierTokens() {
        jdbc.update("UPDATE sys_user SET password='old-password',auth_version=0 WHERE id=7");
        String earlier = jwt.generateToken(7L, "alice", com.nfu.pettravel.enums.UserRole.USER);
        assertThat(mapper.upgradeLegacyPassword(7L, UPDATED, encoder.encode("old-password"), UPDATED.plusSeconds(1)))
                .isOne();
        assertThat(jdbc.queryForObject("SELECT auth_version FROM sys_user WHERE id=7", Long.class)).isEqualTo(1);
        assertThatThrownBy(() -> authentication.authenticate(earlier)).isInstanceOf(BusinessException.class);
    }
}

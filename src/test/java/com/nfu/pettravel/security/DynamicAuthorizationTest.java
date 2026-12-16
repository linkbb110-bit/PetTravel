package com.nfu.pettravel.security;

import com.nfu.pettravel.entity.SysUser;
import com.nfu.pettravel.enums.UserRole;
import com.nfu.pettravel.mapper.SysUserMapper;
import com.nfu.pettravel.utils.UserContext;
import com.nfu.pettravel.websocket.AdminWebSocketHandler;
import com.nfu.pettravel.websocket.AdminWebSocketHandshakeInterceptor;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class DynamicAuthorizationTest {
    private static final String SECRET = "test-only-jwt-secret-not-for-production-at-least-32-bytes";
    @Autowired MockMvc mvc;
    @Autowired AdminWebSocketHandshakeInterceptor handshakeInterceptor;
    @Autowired AdminWebSocketHandler handler;
    @MockBean SysUserMapper mapper;
    private SysUser current;
    private WebSocketSession session;

    @BeforeEach
    void enabledUser() {
        current = new SysUser();
        current.setId(7L);
        current.setRoleType(UserRole.USER);
        current.setStatus(1);
        current.setIsDeleted(0);
        when(mapper.selectById(7L)).thenReturn(current);
    }

    @AfterEach
    void cleanContext() {
        UserContext.removeUserId();
        if (session != null) {
            handler.afterConnectionClosed(session, CloseStatus.NORMAL);
        }
    }

    @Test
    void normalAndLegacyZeroVersionTokensAccessOwnIdentity() throws Exception {
        mvc.perform(get("/api/user/me").header("Authorization", "Bearer " + token(0, UserRole.USER)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").value(7));
        mvc.perform(get("/api/user/me").header("Authorization", "Bearer " + token(null, UserRole.USER)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").value(7));
    }

    @Test
    void supportAdminQueueUsesTheCurrentDatabaseRole() throws Exception {
        mvc.perform(get("/api/admin/support/tickets").header("Authorization", "Bearer " + token(0, UserRole.ADMIN)))
                .andExpect(status().isForbidden());
    }

    @Test
    void mismatchedVersionReturns401() throws Exception {
        mvc.perform(get("/api/user/me").header("Authorization", "Bearer " + token(1, UserRole.USER)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void disabledUserReturns403BeforeVersionMismatch() throws Exception {
        current.setStatus(0);
        mvc.perform(get("/api/user/me").header("Authorization", "Bearer " + token(1, UserRole.USER)))
                .andExpect(status().isForbidden());
    }

    @Test
    void deletedAndMissingUsersReturn401() throws Exception {
        current.setIsDeleted(1);
        mvc.perform(get("/api/user/me").header("Authorization", "Bearer " + token(null, UserRole.USER)))
                .andExpect(status().isUnauthorized());
        when(mapper.selectById(7L)).thenReturn(null);
        mvc.perform(get("/api/user/me").header("Authorization", "Bearer " + token(0, UserRole.USER)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void databaseOutageReturns503AndDoesNotRunController() throws Exception {
        when(mapper.selectById(7L)).thenThrow(new DataAccessResourceFailureException("test database offline"));
        mvc.perform(get("/api/user/me").header("Authorization", "Bearer " + token(0, UserRole.USER)))
                .andExpect(status().isServiceUnavailable());
        assertThat(UserContext.getUserId()).isNull();
    }

    @Test
    void adminRoleSnapshotCannotOverrideCurrentUserRole() throws Exception {
        mvc.perform(post("/api/order/123/complete").header("Authorization", "Bearer " + token(0, UserRole.ADMIN)))
                .andExpect(status().isForbidden());
    }

    @Test
    void invalidTokenClearsAnyStaleThreadIdentity() throws Exception {
        UserContext.setUser(99L, UserRole.ADMIN);
        mvc.perform(get("/api/user/me").header("Authorization", "Bearer invalid-token"))
                .andExpect(status().isUnauthorized());
        assertThat(UserContext.getUserId()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"-1", "0.5", "9223372036854775808", "\"0\""})
    void malformedVersionIsNotAcceptedAsLegacyZero(String jsonValue) throws Exception {
        Object value = new com.fasterxml.jackson.databind.ObjectMapper().readValue(jsonValue, Object.class);
        mvc.perform(get("/api/user/me").header("Authorization", "Bearer " + token(value, UserRole.USER)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void expiredTokenReturns401WithoutReadingDatabase() throws Exception {
        String expired = Jwts.builder().claim("userId", 7).claim("role", 0).claim("auth_version", 0)
                .expiration(Date.from(Instant.now().minusSeconds(60)))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8))).compact();
        mvc.perform(get("/api/user/me").header("Authorization", "Bearer " + expired))
                .andExpect(status().isUnauthorized());
        verify(mapper, never()).selectById(any());
    }

    @Test
    void websocketUsesDatabaseRoleForBothDirections() {
        assertThat(handshake(token(0, UserRole.ADMIN), false).status()).isEqualTo(403);
        current.setRoleType(UserRole.ADMIN);
        assertThat(handshake(token(null, UserRole.USER), true).allowed()).isTrue();
    }

    @Test
    void websocketDisabledUserIs403AndVersionMismatchIs401() {
        current.setRoleType(UserRole.ADMIN);
        current.setStatus(0);
        assertThat(handshake(token(1, UserRole.ADMIN), false).status()).isEqualTo(403);
        current.setStatus(1);
        assertThat(handshake(token(1, UserRole.ADMIN), false).status()).isEqualTo(401);
    }

    @Test
    void websocketDatabaseOutageReturns503() {
        when(mapper.selectById(7L)).thenThrow(new DataAccessResourceFailureException("test database offline"));
        Handshake result = handshake(token(0, UserRole.ADMIN), false);
        assertThat(result.allowed()).isFalse();
        assertThat(result.status()).isEqualTo(503);
    }

    @Test
    void alreadyConnectedAdminStopsReceivingAfterDisable() throws Exception {
        current.setRoleType(UserRole.ADMIN);
        connect(token(0, UserRole.ADMIN));
        current.setStatus(0);
        handler.sendToAllAdmins("NEW_ORDER:1");
        verify(session, never()).sendMessage(any());
        verify(session).close(CloseStatus.POLICY_VIOLATION);
    }

    @Test
    void alreadyConnectedAdminStopsReceivingAfterRoleChange() throws Exception {
        current.setRoleType(UserRole.ADMIN);
        connect(token(0, UserRole.ADMIN));
        current.setRoleType(UserRole.USER);
        handler.sendToAllAdmins("NEW_ORDER:1");
        verify(session, never()).sendMessage(any());
        verify(session).close(CloseStatus.POLICY_VIOLATION);
    }

    @Test
    void alreadyConnectedAdminFailsClosedOnDatabaseOutage() throws Exception {
        current.setRoleType(UserRole.ADMIN);
        connect(token(0, UserRole.ADMIN));
        when(mapper.selectById(7L)).thenThrow(new DataAccessResourceFailureException("test database offline"));
        handler.sendToAllAdmins("NEW_ORDER:1");
        verify(session, never()).sendMessage(any());
        verify(session).close(CloseStatus.SERVER_ERROR);
    }

    @Test
    void connectedAdminCanReceiveUntilVersionIsRevoked() throws Exception {
        current.setRoleType(UserRole.ADMIN);
        connect(token(0, UserRole.ADMIN));
        handler.sendToAllAdmins("NEW_ORDER:1");
        verify(session, times(1)).sendMessage(any());
        current.setAuthVersion(1L);
        handler.sendToAllAdmins("NEW_ORDER:2");
        verify(session, times(1)).sendMessage(any());
        verify(session).close(CloseStatus.POLICY_VIOLATION);
        assertThat(session.getAttributes().values()).noneMatch(value -> value instanceof String);
    }

    @Test
    void connectedAdminCannotReceiveAfterTokenExpiration() throws Exception {
        current.setRoleType(UserRole.ADMIN);
        connect(token(0, UserRole.ADMIN));
        session.getAttributes().put(AdminWebSocketHandshakeInterceptor.IDENTITY_ATTRIBUTE,
                new com.nfu.pettravel.service.TokenAuthenticationService.AuthenticatedUser(
                        7L, UserRole.ADMIN, 0L, Instant.now().minusSeconds(1)));
        handler.sendToAllAdmins("NEW_ORDER:1");
        verify(session, never()).sendMessage(any());
        verify(session).close(CloseStatus.POLICY_VIOLATION);
    }

    @Test
    void legacyTokenIsRevokedOnceDatabaseVersionChanges() throws Exception {
        current.setAuthVersion(1L);
        mvc.perform(get("/api/user/me").header("Authorization", "Bearer " + token(null, UserRole.USER)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void explicitNullVersionIsNotReclassifiedAsLegacyZero() throws Exception {
        String payload = "{\"userId\":7,\"role\":0,\"auth_version\":null,\"exp\":"
                + Instant.now().plusSeconds(3600).getEpochSecond() + "}";
        String signed = Jwts.builder().content(payload)
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8))).compact();
        mvc.perform(get("/api/user/me").header("Authorization", "Bearer " + signed))
                .andExpect(status().isUnauthorized());
        assertThat(handshake(signed, false).status()).isEqualTo(401);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void duplicateVersionClaimsAreRejected(int firstVersion) throws Exception {
        String payload = "{\"userId\":7,\"role\":0,\"auth_version\":" + firstVersion
                + ",\"auth_version\":0,\"exp\":" + Instant.now().plusSeconds(3600).getEpochSecond() + "}";
        String signed = Jwts.builder().content(payload)
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8))).compact();
        mvc.perform(get("/api/user/me").header("Authorization", "Bearer " + signed))
                .andExpect(status().isUnauthorized());
        assertThat(handshake(signed, false).status()).isEqualTo(401);
    }

    private void connect(String token) {
        Handshake result = handshake(token, false);
        assertThat(result.allowed()).isTrue();
        session = mock(WebSocketSession.class);
        when(session.getId()).thenReturn(java.util.UUID.randomUUID().toString());
        when(session.isOpen()).thenReturn(true);
        when(session.getAttributes()).thenReturn(result.attributes());
        handler.afterConnectionEstablished(session);
    }

    private Handshake handshake(String token, boolean browser) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(browser ? "Sec-WebSocket-Protocol" : "Authorization",
                browser ? "bearer, " + token : "Bearer " + token);
        MockHttpServletResponse response = new MockHttpServletResponse();
        Map<String, Object> attributes = new HashMap<>();
        boolean allowed = handshakeInterceptor.beforeHandshake(
                new ServletServerHttpRequest(request), new ServletServerHttpResponse(response), null, attributes);
        return new Handshake(allowed, response.getStatus(), attributes);
    }

    private String token(Object version, UserRole snapshot) {
        var builder = Jwts.builder().subject("test-user").claim("userId", 7L)
                .claim("role", snapshot.getCode()).expiration(Date.from(Instant.now().plusSeconds(3600)));
        if (version != null) {
            builder.claim("auth_version", version);
        }
        return builder.signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8))).compact();
    }

    private record Handshake(boolean allowed, int status, Map<String, Object> attributes) { }
}

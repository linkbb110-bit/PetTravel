package com.nfu.pettravel.service;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SessionBookingModeTest {
    private static final List<String> CUTOVER_INDEXES =
            List.of("uk_order_legacy_route_active", "uk_order_session_pet_active");

    @Test
    void shouldRejectLegacyWritersAfterTheIndexCutover() {
        SessionBookingMode mode = mysqlMode(SessionBookingMode.Mode.LEGACY, CUTOVER_INDEXES);

        assertThatThrownBy(() -> mode.run(null)).isInstanceOf(IllegalStateException.class);
        assertThat(mode.allowsLegacyBooking()).isFalse();
    }

    @Test
    void shouldRejectSessionWritersBeforeTheIndexCutover() {
        SessionBookingMode mode = mysqlMode(SessionBookingMode.Mode.SESSION,
                List.of("uk_order_user_route_active", "uk_order_legacy_route_active", "uk_order_session_pet_active"));

        assertThatThrownBy(() -> mode.run(null)).isInstanceOf(IllegalStateException.class);
        assertThat(mode.allowsSessionBooking()).isFalse();
    }

    @Test
    void shouldAcceptOnlyTheNewEntryAfterVerifyingTheIndexes() {
        SessionBookingMode mode = mysqlMode(SessionBookingMode.Mode.SESSION, CUTOVER_INDEXES);

        assertThat(mode.allowsSessionBooking()).isFalse();
        mode.run(null);
        assertThat(mode.allowsSessionBooking()).isTrue();
        assertThat(mode.allowsLegacyBooking()).isFalse();
    }

    @Test
    void shouldKeepBothEntriesClosedInMaintenanceMode() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        SessionBookingMode mode = new SessionBookingMode(jdbc, SessionBookingMode.Mode.DISABLED);
        mode.run(null);

        assertThat(mode.allowsSessionBooking()).isFalse();
        assertThat(mode.allowsLegacyBooking()).isFalse();
        verifyNoInteractions(jdbc);
    }

    private SessionBookingMode mysqlMode(SessionBookingMode.Mode mode, List<String> indexes) {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.execute(org.mockito.ArgumentMatchers.<ConnectionCallback<Boolean>>any())).thenReturn(true);
        when(jdbc.queryForList(anyString(), eq(String.class))).thenReturn(indexes);
        return new SessionBookingMode(jdbc, mode);
    }
}

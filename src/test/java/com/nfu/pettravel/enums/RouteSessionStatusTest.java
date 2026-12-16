package com.nfu.pettravel.enums;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class RouteSessionStatusTest {
    @Test
    void shouldSeparateStoppingSalesFromTerminalCancellation() {
        assertThat(RouteSessionStatus.DRAFT.canTransitionTo(RouteSessionStatus.PUBLISHED)).isTrue();
        assertThat(RouteSessionStatus.DRAFT.canTransitionTo(RouteSessionStatus.SALES_STOPPED)).isFalse();
        assertThat(RouteSessionStatus.PUBLISHED.canTransitionTo(RouteSessionStatus.SALES_STOPPED)).isTrue();
        assertThat(RouteSessionStatus.SALES_STOPPED.canTransitionTo(RouteSessionStatus.PUBLISHED)).isTrue();
        assertThat(RouteSessionStatus.SALES_STOPPED.canTransitionTo(RouteSessionStatus.DRAFT)).isFalse();
        assertThat(RouteSessionStatus.CANCELLED.canTransitionTo(RouteSessionStatus.PUBLISHED)).isFalse();
        assertThat(RouteSessionStatus.FINISHED.canTransitionTo(RouteSessionStatus.PUBLISHED)).isFalse();
    }
}

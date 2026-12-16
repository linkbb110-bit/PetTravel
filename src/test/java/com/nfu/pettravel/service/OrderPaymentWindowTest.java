package com.nfu.pettravel.service;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

class OrderPaymentWindowTest {
    @Test
    void shouldComputeTheCutoffBeforeTruncatingToDatabasePrecision() {
        LocalDateTime createdAt = LocalDateTime.of(2026, 12, 10, 9, 0);
        Duration window = Duration.ofMinutes(2).plusNanos(501);
        Clock clock = Clock.fixed(createdAt.plus(window).toInstant(ZoneOffset.UTC), ZoneOffset.UTC);
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("orderClock", clock);
        OrderPaymentWindow paymentWindow = new OrderPaymentWindow(beans.getBeanProvider(Clock.class), window);

        assertThat(paymentWindow.expiredCreationCutoff(paymentWindow.now())).isEqualTo(createdAt);
    }
}

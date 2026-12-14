package com.nfu.pettravel.payment.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nfu.pettravel.service.OrderPaymentWindow;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Clock;

/** 带模拟器连接配置时提供渠道实现，演示模式本身不依赖外部进程。 */
@Configuration(proxyBeanMethods = false)
public class SimulatorGatewayConfiguration {
    @Bean
    @ConditionalOnProperty(name = "pettravel.trade.simulator-url")
    PaymentGateway paymentGateway(ObjectMapper mapper,
                                  @Value("${pettravel.trade.simulator-url}") String url,
                                  @Value("${pettravel.trade.provider-account}") String account) {
        return new SimulatorPaymentGateway(url, account, requiredEnvironment("PETTRAVEL_TRADE_SIMULATOR_KEY"),
                requiredEnvironment("PETTRAVEL_TRADE_WEBHOOK_SECRET"), mapper, Clock.systemUTC());
    }

    @Bean
    ApplicationRunner requireGatewayForTradeMode(OrderPaymentWindow paymentWindow,
                                                 ObjectProvider<PaymentGateway> gateways, JdbcTemplate jdbc) {
        return args -> {
            if (gateways.getIfAvailable() != null) {
                return;
            }
            // 暂停新支付不应让旧交易失去收件及对账能力。即使订单已关闭，仍可能到达晚扣款证据。
            boolean hasGatewayOrders = Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM appointment_order WHERE payment_policy = 'GATEWAY')
                    """, Boolean.class));
            if (paymentWindow.gatewayMode() || hasGatewayOrders) {
                throw new IllegalStateException("网关模式或既有网关订单需要保留模拟支付渠道配置");
            }
        };
    }

    private static String requiredEnvironment(String name) {
        String value = System.getenv(name);
        if (value == null || !value.matches("[!-~]{32,128}")) {
            throw new IllegalStateException("请设置支付模拟器所需环境变量 " + name);
        }
        return value;
    }
}

package com.nfu.pettravel.payment.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

class SimulatorPaymentGatewayTest {
    private static final String FIXTURE_KEY = "simulator-transport-key-unit-test-only";
    private static final String FIXTURE_SIGNING = "simulator-webhook-signing-test-only";
    private static final Instant NOW = Instant.parse("2026-12-13T00:00:00Z");
    private static final String TIMESTAMP = Long.toString(NOW.getEpochSecond());

    private final SimulatorPaymentGateway gateway = gateway("http://127.0.0.1:18477");

    @Test
    void retainsLongOrderIdentityAndTrustedProviderTimeAcrossTheWire() throws Exception {
        byte[] payload = """
                {"eventId":"event-001","providerAccount":"sim-account","eventType":"PAYMENT",
                "eventStatus":"SUCCEEDED","orderId":"8999999999999999999","merchantPaymentNo":"merchant-001",
                "providerPaymentNo":"provider-001","amountMinor":251,"currency":"CNY",
                "occurredAt":"2026-12-12T23:59:55Z"}
                """.getBytes(StandardCharsets.UTF_8);

        PaymentGateway.Observation received = gateway.verifyCallback(payload, TIMESTAMP, sign(TIMESTAMP, payload));

        assertThat(received.orderId()).isEqualTo(8_999_999_999_999_999_999L);
        assertThat(received.occurredAt()).isEqualTo(NOW.minusSeconds(5));
        assertThat(received.amountMinor()).isEqualTo(251);
        assertThat(received.providerAccount()).isEqualTo("sim-account");
    }

    @Test
    void requiresAuthenticityOfEveryBodyByteAndAFreshSignedTimestamp() throws Exception {
        byte[] message = "{}".getBytes(StandardCharsets.UTF_8);
        byte[] changedMessage = "{ }".getBytes(StandardCharsets.UTF_8);
        String goodSignature = sign(TIMESTAMP, message);
        String old = Long.toString(NOW.minusSeconds(301).getEpochSecond());
        String oldSignature = sign(old, message);

        assertThatIllegalArgumentException().isThrownBy(() -> gateway.verifyCallback(changedMessage, TIMESTAMP, goodSignature));
        assertThatIllegalArgumentException().isThrownBy(() -> gateway.verifyCallback(message, old, oldSignature));
    }

    @Test
    void normalizesSignedUnknownEventsAndPreservesStableAnomalyEvidence() throws Exception {
        byte[] unsupported = """
                {"eventId":"event-002","providerAccount":"sim-account","eventType":"PAYMENT",
                "eventStatus":"FUTURE_STATE"}
                """.getBytes(StandardCharsets.UTF_8);
        byte[] malformed = "{".getBytes(StandardCharsets.UTF_8);
        String signature = sign(TIMESTAMP, malformed);

        PaymentGateway.Observation event = gateway.verifyCallback(unsupported, TIMESTAMP, sign(TIMESTAMP, unsupported));
        PaymentGateway.Observation invalid = gateway.verifyCallback(malformed, TIMESTAMP, signature);

        assertThat(event.eventId()).isEqualTo("event-002");
        assertThat(event.eventType()).isEqualTo("UNSUPPORTED");
        assertThat(invalid.eventId()).startsWith("UNSUPPORTED_");
        assertThat(invalid).isEqualTo(gateway.verifyCallback(malformed, TIMESTAMP, signature));
    }

    @Test
    void keepsTheTransportAndCheckoutOnTheExplicitLoopbackOrigin() {
        assertThatIllegalStateException().isThrownBy(() -> gateway("http://example.invalid:18477"));
        assertThatIllegalStateException().isThrownBy(() -> gateway("https://127.0.0.1:18477"));
        assertThatIllegalStateException().isThrownBy(() -> gateway("http://user@127.0.0.1:18477"));
        assertThat(gateway.checkoutUrl("merchant-001"))
                .startsWith("http://127.0.0.1:18477/checkout?paymentNo=merchant-001&capability=")
                .doesNotContain(FIXTURE_KEY);
    }

    private static SimulatorPaymentGateway gateway(String url) {
        return new SimulatorPaymentGateway(url, "sim-account", FIXTURE_KEY, FIXTURE_SIGNING,
                new ObjectMapper(), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static String sign(String timestamp, byte[] body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(FIXTURE_SIGNING.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update((timestamp + ".").getBytes(StandardCharsets.US_ASCII));
        return HexFormat.of().formatHex(mac.doFinal(body));
    }
}

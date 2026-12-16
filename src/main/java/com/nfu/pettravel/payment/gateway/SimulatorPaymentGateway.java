package com.nfu.pettravel.payment.gateway;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/** 只允许访问显式配置的本地模拟器，拒绝重定向并限制整个响应体的尺寸和耗时。 */
final class SimulatorPaymentGateway implements PaymentGateway {
    static final int MAX_PAYLOAD_BYTES = 16 * 1024;

    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration WEBHOOK_WINDOW = Duration.ofMinutes(5);
    private static final Pattern WIRE_IDENTIFIER = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");
    private static final Pattern HEX_SIGNATURE = Pattern.compile("[a-f0-9]{64}");
    private static final long MAX_WIRE_AMOUNT = 9_999_999_999L;
    private static final Set<String> PAYMENT_STATES = Set.of("OPEN", "SUCCEEDED", "CLOSED", "NOT_FOUND");
    private static final Set<String> REFUND_STATES = Set.of("SUCCEEDED", "FAILED", "ALREADY_REFUNDED", "NOT_FOUND");

    private final URI origin;
    private final String account;
    private final String transportKey;
    private final byte[] webhookSecret;
    private final ObjectMapper json;
    private final Clock clock;
    private final HttpClient client;

    SimulatorPaymentGateway(String url, String account, String transportKey, String webhookSecret,
                            ObjectMapper mapper, Clock clock) {
        this.origin = simulatorOrigin(url);
        this.account = validateIdentifier(account, 64);
        this.transportKey = transportKey;
        this.webhookSecret = webhookSecret.getBytes(StandardCharsets.UTF_8);
        this.json = mapper.copy().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.clock = clock;
        this.client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
                .proxy(ProxySelector.of(null)).connectTimeout(Duration.ofSeconds(1)).build();
    }

    @Override
    public Observation createPayment(PaymentCommand command) {
        return send("payments/create", paymentBody(command));
    }

    @Override
    public Observation queryPayment(PaymentCommand command) {
        return send("payments/query", paymentBody(command));
    }

    @Override
    public Observation closePayment(PaymentCommand command) {
        return send("payments/close", paymentBody(command));
    }

    @Override
    public Observation requestRefund(RefundCommand command) {
        return send("refunds/create", refundBody(command));
    }

    @Override
    public Observation queryRefund(RefundCommand command) {
        return send("refunds/query", refundBody(command));
    }

    @Override
    public Observation verifyCallback(byte[] rawBody, String timestamp, String signature) {
        if (rawBody == null || rawBody.length > MAX_PAYLOAD_BYTES || timestamp == null
                || !timestamp.matches("[0-9]{1,12}") || signature == null
                || !HEX_SIGNATURE.matcher(signature).matches()) {
            throw rejectedSignature();
        }
        Instant sent = Instant.ofEpochSecond(Long.parseLong(timestamp));
        Instant now = clock.instant();
        if (sent.isBefore(now.minus(WEBHOOK_WINDOW)) || sent.isAfter(now.plus(WEBHOOK_WINDOW))) {
            throw rejectedSignature();
        }
        byte[] signedPrefix = (timestamp + ".").getBytes(StandardCharsets.US_ASCII);
        if (!MessageDigest.isEqual(HexFormat.of().parseHex(signature),
                hmac(webhookSecret, signedPrefix, rawBody))) {
            throw rejectedSignature();
        }
        // 验签与协议解释分开。无法解释的已认证内容以稳定摘要进入耐久异常路径。
        try {
            return readObservation(rawBody);
        } catch (IOException | IllegalArgumentException | DateTimeException failure) {
            return unsupportedObservation(digest(rawBody));
        }
    }

    @Override
    public String providerAccount() {
        return account;
    }

    @Override
    public String checkoutUrl(String merchantPaymentNo) {
        String payment = validateIdentifier(merchantPaymentNo, 64);
        byte[] prefix = "checkout:".getBytes(StandardCharsets.US_ASCII);
        byte[] value = (account + ":" + payment).getBytes(StandardCharsets.US_ASCII);
        String capability = HexFormat.of().formatHex(hmac(transportKey.getBytes(StandardCharsets.UTF_8), prefix, value));
        return origin.resolve("/checkout?paymentNo=" + payment + "&capability=" + capability).toString();
    }

    private static URI simulatorOrigin(String url) {
        URI uri = URI.create(url);
        if (!"http".equals(uri.getScheme()) || !"127.0.0.1".equals(uri.getHost()) || uri.getPort() < 1
                || uri.getPort() > 65_535 || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                || uri.getRawFragment() != null || !Set.of("", "/").contains(uri.getRawPath())) {
            throw new IllegalStateException("模拟网关地址须为本地 http://127.0.0.1:端口");
        }
        return uri;
    }

    private static Map<String, Object> paymentBody(PaymentCommand command) {
        return Map.of("merchantPaymentNo", command.merchantPaymentNo(), "orderId", Long.toString(command.orderId()),
                "amountMinor", command.amountMinor(), "currency", command.currency());
    }

    private static Map<String, Object> refundBody(RefundCommand command) {
        return Map.of("merchantRefundNo", command.merchantRefundNo(), "merchantPaymentNo", command.merchantPaymentNo(),
                "orderId", Long.toString(command.orderId()), "amountMinor", command.amountMinor(),
                "currency", command.currency());
    }

    private Observation send(String path, Map<String, Object> command) {
        CompletableFuture<HttpResponse<byte[]>> exchange = null;
        try {
            HttpRequest request = HttpRequest.newBuilder(origin.resolve("/v1/" + path)).timeout(REQUEST_TIMEOUT)
                    .header("Content-Type", "application/json").header("X-Simulator-Key", transportKey)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(command))).build();
            exchange = client.sendAsync(request, ignored -> new BoundedBody());
            HttpResponse<byte[]> response = exchange.get(REQUEST_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            if (response.statusCode() != 200) {
                throw new Unavailable("模拟渠道未确认请求结果");
            }
            return readObservation(response.body());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new Unavailable("模拟渠道请求被中断");
        } catch (IOException | ExecutionException | TimeoutException | IllegalArgumentException | DateTimeException failure) {
            // 结果未知，异常中保留了传输细节的第三方消息不进入应用日志。
            throw new Unavailable("模拟渠道结果未知");
        } finally {
            if (exchange != null && !exchange.isDone()) {
                exchange.cancel(true);
            }
        }
    }

    private Observation readObservation(byte[] body) throws IOException {
        JsonNode node = json.readTree(body);
        if (node == null || !node.isObject()) {
            throw new IllegalArgumentException("渠道证据不是对象");
        }
        String eventId = identifier(node, "eventId", 128);
        String provider = identifier(node, "providerAccount", 64);
        String eventType = identifier(node, "eventType", 32);
        String eventStatus = identifier(node, "eventStatus", 32);
        if (eventId == null || provider == null || eventType == null || eventStatus == null) {
            throw new IllegalArgumentException("渠道证据缺少身份字段");
        }
        if (!("PAYMENT".equals(eventType) && PAYMENT_STATES.contains(eventStatus)
                || "REFUND".equals(eventType) && REFUND_STATES.contains(eventStatus))) {
            return new Observation(eventId, provider, "UNSUPPORTED", "UNSUPPORTED", null,
                    identifier(node, "merchantPaymentNo", 64), identifier(node, "providerPaymentNo", 128),
                    identifier(node, "merchantRefundNo", 64), identifier(node, "providerRefundNo", 128),
                    null, null, null);
        }
        JsonNode id = node.path("orderId");
        if (!id.isTextual() || !id.textValue().matches("[1-9][0-9]{0,18}")) {
            throw new IllegalArgumentException("渠道证据缺少订单归属");
        }
        JsonNode amount = node.path("amountMinor");
        if (!amount.isIntegralNumber() || !amount.canConvertToLong() || amount.longValue() < 1
                || amount.longValue() > MAX_WIRE_AMOUNT) {
            throw new IllegalArgumentException("渠道金额无效");
        }
        String currency = identifier(node, "currency", 3);
        if (currency == null || currency.length() != 3) {
            throw new IllegalArgumentException("渠道币种无效");
        }
        JsonNode occurredAt = node.path("occurredAt");
        return new Observation(eventId, provider, eventType, eventStatus, Long.parseLong(id.textValue()),
                identifier(node, "merchantPaymentNo", 64), identifier(node, "providerPaymentNo", 128),
                identifier(node, "merchantRefundNo", 64), identifier(node, "providerRefundNo", 128),
                amount.longValue(), currency, occurredAt.isNull() || occurredAt.isMissingNode()
                        ? null : Instant.parse(occurredAt.asText()));
    }

    private static String identifier(JsonNode node, String field, int maximum) {
        JsonNode value = node.path(field);
        if (value.isNull() || value.isMissingNode()) {
            return null;
        }
        return validateIdentifier(value.isTextual() ? value.textValue() : null, maximum);
    }

    private static String validateIdentifier(String value, int maximum) {
        if (value == null || value.length() > maximum || !WIRE_IDENTIFIER.matcher(value).matches()) {
            throw new IllegalArgumentException("渠道标识无效");
        }
        return value;
    }

    private static IllegalArgumentException rejectedSignature() {
        return new IllegalArgumentException("模拟渠道签名无效或已过期");
    }

    private Observation unsupportedObservation(String digest) {
        return new Observation("UNSUPPORTED_" + digest, account, "UNSUPPORTED", "UNSUPPORTED",
                null, null, null, null, null, null, null, null);
    }

    private static byte[] hmac(byte[] secret, byte[] prefix, byte[] value) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            mac.update(prefix);
            return mac.doFinal(value);
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("无法初始化渠道验签", failure);
        }
    }

    private static String digest(byte[] body) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("无法计算渠道证据摘要", failure);
        }
    }

    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private final ByteArrayOutputStream output = new ByteArrayOutputStream();
        private Flow.Subscription subscription;

        @Override
        public CompletionStage<byte[]> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(1);
        }

        @Override
        public void onNext(List<ByteBuffer> parts) {
            for (ByteBuffer part : parts) {
                if (part.remaining() > MAX_PAYLOAD_BYTES - output.size()) {
                    subscription.cancel();
                    result.completeExceptionally(new IOException("模拟渠道响应大小超过限制"));
                    return;
                }
                byte[] bytes = new byte[part.remaining()];
                part.get(bytes);
                output.writeBytes(bytes);
            }
            subscription.request(1);
        }

        @Override
        public void onError(Throwable failure) {
            result.completeExceptionally(failure);
        }

        @Override
        public void onComplete() {
            result.complete(output.toByteArray());
        }
    }
}

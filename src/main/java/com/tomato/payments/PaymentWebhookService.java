package com.tomato.payments;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.common.error.ApiException;
import com.tomato.orders.OrderDispatchPublisher;
import com.tomato.orders.OrderStatus;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

@Service
public class PaymentWebhookService {

    public record PaymentData(@JsonProperty("order_id") String orderId, Integer amount) {
    }

    public record WebhookEvent(String id, String type, PaymentData data) {
    }

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final OrderDispatchPublisher publisher;
    private final byte[] webhookSecret;
    private final long toleranceSeconds;

    public PaymentWebhookService(
            JdbcTemplate jdbcTemplate,
            ObjectMapper objectMapper,
            OrderDispatchPublisher publisher,
            @Value("${tomato.webhook.secret}") String webhookSecret,
            @Value("${tomato.webhook.tolerance-seconds:300}") long toleranceSeconds) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.publisher = publisher;
        this.webhookSecret = webhookSecret.getBytes(StandardCharsets.UTF_8);
        this.toleranceSeconds = toleranceSeconds;
    }

    @Transactional
    public Map<String, Object> processWebhook(String signatureHeader, String rawBody) {
        verifySignature(signatureHeader, rawBody);

        WebhookEvent event;
        try {
            event = objectMapper.readValue(rawBody, WebhookEvent.class);
        } catch (Exception e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_JSON", "Malformed webhook payload");
        }

        if (event.id() == null || event.id().isBlank()
                || event.type() == null || event.data() == null
                || event.data().orderId() == null || event.data().orderId().isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "Missing required webhook fields");
        }

        String orderId = event.data().orderId();
        int amount = event.data().amount() != null ? event.data().amount() : 0;

        List<Map<String, Object>> orders = jdbcTemplate.queryForList(
                "SELECT status, rider_id FROM orders WHERE id = ? FOR UPDATE", orderId);
        if (orders.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found");
        }

        int inserted = jdbcTemplate.update("""
                INSERT INTO payment_events (event_id, order_id, event_type, amount)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (event_id) DO NOTHING
                """,
                event.id(), orderId, event.type(), amount);

        if (inserted == 0) {
            return Map.of("status", "already_processed", "event_id", event.id());
        }

        if ("payment.succeeded".equals(event.type())) {
            String currentStatus = (String) orders.get(0).get("status");
            String riderId = (String) orders.get(0).get("rider_id");

            if ("PLACED".equals(currentStatus)) {
                jdbcTemplate.update(
                        "UPDATE orders SET status = 'ACCEPTED', payment_status = 'PAID', updated_at = NOW(), version = version + 1 WHERE id = ?",
                        orderId);
                jdbcTemplate.update(
                        "INSERT INTO order_events (order_id, event_type, metadata) VALUES (?, 'PAYMENT_SUCCEEDED', '{}'::jsonb)",
                        orderId);

                if (TransactionSynchronizationManager.isSynchronizationActive()) {
                    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            publisher.publishStatusUpdate(orderId, OrderStatus.ACCEPTED, riderId);
                        }
                    });
                } else {
                    publisher.publishStatusUpdate(orderId, OrderStatus.ACCEPTED, riderId);
                }
            }
        }

        return Map.of("status", "processed", "event_id", event.id(), "order_id", orderId);
    }

    private void verifySignature(String header, String rawBody) {
        if (header == null || header.isBlank()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE", "Missing X-Signature header");
        }

        String timestampStr = null;
        String signatureHex = null;
        for (String part : header.split(",")) {
            String[] kv = part.trim().split("=", 2);
            if (kv.length == 2) {
                if ("t".equals(kv[0])) {
                    timestampStr = kv[1].trim();
                } else if ("v1".equals(kv[0])) {
                    signatureHex = kv[1].trim();
                }
            }
        }

        if (timestampStr == null || signatureHex == null) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE", "Malformed X-Signature header");
        }

        long timestamp;
        try {
            timestamp = Long.parseLong(timestampStr);
        } catch (NumberFormatException e) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE", "Invalid signature timestamp");
        }

        long now = Instant.now().getEpochSecond();
        if (Math.abs(now - timestamp) > toleranceSeconds) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "STALE_WEBHOOK_TIMESTAMP", "Webhook timestamp outside tolerance");
        }

        byte[] expectedBytes = computeHmacSha256(timestampStr + "." + rawBody);
        byte[] actualBytes;
        try {
            actualBytes = HexFormat.of().parseHex(signatureHex);
        } catch (IllegalArgumentException e) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE", "Invalid signature hex");
        }

        if (!MessageDigest.isEqual(expectedBytes, actualBytes)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE", "Signature mismatch");
        }
    }

    private byte[] computeHmacSha256(String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(webhookSecret, "HmacSHA256"));
            return mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Failed to compute HMAC-SHA256", e);
        }
    }
}

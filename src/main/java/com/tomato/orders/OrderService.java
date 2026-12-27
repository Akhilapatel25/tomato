package com.tomato.orders;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.auth.AuthPrincipal;
import com.tomato.common.error.ApiException;
import com.tomato.orders.OrderDtos.CreateOrderRequest;
import com.tomato.orders.OrderDtos.OrderResponse;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class OrderService {

    private static final RowMapper<OrderResponse> ORDER_MAPPER = (rs, rowNum) -> mapOrder(rs);

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final OrderDispatchPublisher publisher;

    public OrderService(
            JdbcTemplate jdbcTemplate,
            ObjectMapper objectMapper,
            OrderDispatchPublisher publisher) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.publisher = publisher;
    }

    @Transactional
    public OrderCreationResult createOrder(AuthPrincipal principal, String idempotencyKey, CreateOrderRequest req) {
        if (!principal.isAdmin() && !"customer".equalsIgnoreCase(principal.role())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Only customers can create orders");
        }
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "MISSING_HEADER", "Idempotency-Key header is required");
        }

        String itemsJson = toJson(req.items() == null ? List.of() : req.items());
        String requestHash = sha256(principal.actorId() + "|" + req.restaurantId() + "|" + req.total()
                + "|" + req.deliveryLat() + "|" + req.deliveryLng() + "|" + itemsJson);

        // Serialize concurrent requests sharing the same Idempotency-Key (even before the row exists)
        jdbcTemplate.query("SELECT pg_advisory_xact_lock(hashtext(?))", rs -> null, idempotencyKey);

        List<Map<String, Object>> existing = jdbcTemplate.queryForList(
                "SELECT request_hash, response_status, response_body::text AS response_body FROM idempotency_keys WHERE key = ?",
                idempotencyKey);

        if (!existing.isEmpty()) {
            Map<String, Object> row = existing.get(0);
            String storedHash = (String) row.get("request_hash");
            if (!requestHash.equals(storedHash)) {
                throw new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSE",
                        "Idempotency-Key already used with a different request payload");
            }
            int status = ((Number) row.get("response_status")).intValue();
            OrderResponse body = fromJson((String) row.get("response_body"), OrderResponse.class);
            return new OrderCreationResult(status, body);
        }

        Integer restCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM restaurants WHERE id = ?", Integer.class, req.restaurantId());
        if (restCount == null || restCount == 0) {
            throw new ApiException(HttpStatus.NOT_FOUND, "RESTAURANT_NOT_FOUND", "Restaurant not found");
        }

        String orderId = "ord_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        jdbcTemplate.update("""
                INSERT INTO orders (id, customer_id, restaurant_id, status, total, items, delivery_lat, delivery_lng, payment_status, idempotency_key)
                VALUES (?, ?, ?, 'PLACED', ?, ?::jsonb, ?, ?, 'PENDING', ?)
                """,
                orderId, principal.actorId(), req.restaurantId(), req.total(), itemsJson,
                req.deliveryLat(), req.deliveryLng(), idempotencyKey);

        jdbcTemplate.update(
                "INSERT INTO order_events (order_id, event_type, metadata) VALUES (?, 'ORDER_PLACED', '{}'::jsonb)",
                orderId);

        OrderResponse created = jdbcTemplate.queryForObject(
                "SELECT * FROM orders WHERE id = ?", ORDER_MAPPER, orderId);

        jdbcTemplate.update("""
                INSERT INTO idempotency_keys (key, request_hash, response_status, response_body)
                VALUES (?, ?, 201, ?::jsonb)
                """,
                idempotencyKey, requestHash, toJson(created));

        return new OrderCreationResult(201, created);
    }

    public OrderResponse getOrder(String orderId, AuthPrincipal principal) {
        OrderResponse order = findOrderOrThrow(orderId);
        authorizeRead(order, principal);
        return order;
    }

    @Transactional
    public OrderResponse transitionStatus(String orderId, OrderStatus targetStatus, AuthPrincipal principal) {
        List<OrderResponse> locked = jdbcTemplate.query(
                "SELECT * FROM orders WHERE id = ? FOR UPDATE", ORDER_MAPPER, orderId);
        if (locked.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found");
        }

        OrderResponse current = locked.get(0);
        validateTransition(current, targetStatus, principal);

        switch (targetStatus) {
            case READY -> jdbcTemplate.update(
                    "UPDATE orders SET status = 'READY', ready_at = NOW(), updated_at = NOW(), version = version + 1 WHERE id = ?",
                    orderId);
            case PICKED_UP -> jdbcTemplate.update(
                    "UPDATE orders SET status = 'PICKED_UP', picked_up_at = NOW(), updated_at = NOW(), version = version + 1 WHERE id = ?",
                    orderId);
            case DELIVERED -> {
                jdbcTemplate.update(
                        "UPDATE orders SET status = 'DELIVERED', delivered_at = NOW(), updated_at = NOW(), version = version + 1 WHERE id = ?",
                        orderId);
                if (current.riderId() != null) {
                    jdbcTemplate.update(
                            "UPDATE riders SET active_orders_count = GREATEST(active_orders_count - 1, 0) WHERE id = ?",
                            current.riderId());
                }
            }
            case CANCELLED -> {
                jdbcTemplate.update(
                        "UPDATE orders SET status = 'CANCELLED', cancelled_at = NOW(), updated_at = NOW(), version = version + 1 WHERE id = ?",
                        orderId);
                jdbcTemplate.update(
                        "UPDATE dispatch_offers SET status = 'SUPERSEDED' WHERE order_id = ? AND status = 'PENDING'",
                        orderId);
                if (current.riderId() != null) {
                    jdbcTemplate.update(
                            "UPDATE riders SET active_orders_count = GREATEST(active_orders_count - 1, 0) WHERE id = ?",
                            current.riderId());
                }
            }
            default -> throw new ApiException(HttpStatus.CONFLICT, "INVALID_STATE_TRANSITION",
                    "Transition to " + targetStatus + " is not allowed via this endpoint");
        }

        jdbcTemplate.update(
                "INSERT INTO order_events (order_id, event_type, metadata) VALUES (?, ?, ?::jsonb)",
                orderId, "STATUS_" + targetStatus.name(),
                toJson(Map.of("actor_id", principal.actorId(), "role", principal.role())));

        OrderResponse updated = findOrderOrThrow(orderId);
        registerAfterCommit(() -> {
            if (targetStatus == OrderStatus.READY) {
                publisher.enqueueForDispatch(orderId);
            }
            publisher.publishStatusUpdate(orderId, targetStatus, updated.riderId());
        });

        return updated;
    }

    private void validateTransition(OrderResponse current, OrderStatus target, AuthPrincipal principal) {
        OrderStatus from = current.status();
        if (from == OrderStatus.DELIVERED || from == OrderStatus.CANCELLED) {
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_STATE_TRANSITION",
                    "Order is already in terminal state " + from);
        }

        boolean legal = switch (from) {
            case PLACED -> target == OrderStatus.CANCELLED;
            case ACCEPTED -> target == OrderStatus.READY || target == OrderStatus.CANCELLED;
            case READY -> target == OrderStatus.PICKED_UP || target == OrderStatus.CANCELLED;
            case PICKED_UP -> target == OrderStatus.DELIVERED;
            default -> false;
        };

        if (!legal) {
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_STATE_TRANSITION",
                    "Cannot transition order from " + from + " to " + target);
        }

        if (target == OrderStatus.PICKED_UP && current.riderId() == null) {
            throw new ApiException(HttpStatus.CONFLICT, "RIDER_NOT_ASSIGNED",
                    "Order cannot be picked up before a rider is assigned");
        }

        if (principal.isAdmin()) {
            return;
        }

        String role = principal.role().toLowerCase();
        boolean authorized = switch (target) {
            case READY -> "restaurant".equals(role) && principal.actorId().equals(current.restaurantId());
            case PICKED_UP, DELIVERED -> "rider".equals(role) && principal.actorId().equals(current.riderId());
            case CANCELLED -> switch (from) {
                case PLACED -> "customer".equals(role) && principal.actorId().equals(current.customerId());
                case ACCEPTED -> ("customer".equals(role) && principal.actorId().equals(current.customerId()))
                        || ("restaurant".equals(role) && principal.actorId().equals(current.restaurantId()));
                case READY -> "restaurant".equals(role) && principal.actorId().equals(current.restaurantId());
                default -> false;
            };
            default -> false;
        };

        if (!authorized) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "Role " + principal.role() + " cannot perform transition " + from + " -> " + target);
        }
    }

    private void authorizeRead(OrderResponse order, AuthPrincipal principal) {
        if (principal.isAdmin()) {
            return;
        }
        String actorId = principal.actorId();
        boolean allowed = switch (principal.role().toLowerCase()) {
            case "customer" -> actorId.equals(order.customerId());
            case "restaurant" -> actorId.equals(order.restaurantId());
            case "rider" -> actorId.equals(order.riderId());
            default -> false;
        };
        if (!allowed) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Access denied for order " + order.id());
        }
    }

    private OrderResponse findOrderOrThrow(String orderId) {
        List<OrderResponse> rows = jdbcTemplate.query(
                "SELECT * FROM orders WHERE id = ?", ORDER_MAPPER, orderId);
        if (rows.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found");
        }
        return rows.get(0);
    }

    private void registerAfterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }

    private static OrderResponse mapOrder(ResultSet rs) throws SQLException {
        return new OrderResponse(
                rs.getString("id"),
                OrderStatus.valueOf(rs.getString("status")),
                rs.getInt("total"),
                rs.getString("customer_id"),
                rs.getString("restaurant_id"),
                rs.getString("rider_id"),
                rs.getString("payment_status"),
                rs.getDouble("delivery_lat"),
                rs.getDouble("delivery_lng"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize JSON", e);
        }
    }

    private <T> T fromJson(String json, Class<T> type) {
        try {
            return objectMapper.readValue(json, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to deserialize JSON", e);
        }
    }

    private String sha256(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public record OrderCreationResult(int statusCode, OrderResponse body) {
    }
}

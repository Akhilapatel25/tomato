package com.tomato.support;

import com.tomato.common.error.ApiException;
import com.tomato.locations.LocationService;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class SupportToolsService {

    private final JdbcTemplate jdbcTemplate;
    private final StringRedisTemplate redisTemplate;

    public SupportToolsService(JdbcTemplate jdbcTemplate, StringRedisTemplate redisTemplate) {
        this.jdbcTemplate = jdbcTemplate;
        this.redisTemplate = redisTemplate;
    }

    public Map<String, Object> getOrderDetails(String orderId) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                SELECT o.id, o.customer_id, o.restaurant_id, r.name AS restaurant_name,
                       o.rider_id, o.status, o.total, o.payment_status,
                       o.created_at, o.ready_at, o.picked_up_at, o.delivered_at, o.cancelled_at,
                       o.delivery_lat, o.delivery_lng, r.lat AS rest_lat, r.lng AS rest_lng
                FROM orders o
                JOIN restaurants r ON r.id = o.restaurant_id
                WHERE o.id = ?
                """,
                orderId);
        if (rows.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found");
        }
        Map<String, Object> row = rows.get(0);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("order_id", row.get("id"));
        result.put("customer_id", row.get("customer_id"));
        result.put("restaurant_id", row.get("restaurant_id"));
        result.put("restaurant_name", row.get("restaurant_name"));
        result.put("rider_id", row.get("rider_id"));
        result.put("status", row.get("status"));
        result.put("total", row.get("total"));
        result.put("payment_status", row.get("payment_status"));
        result.put("created_at", toIso(row.get("created_at")));
        result.put("ready_at", toIso(row.get("ready_at")));
        result.put("picked_up_at", toIso(row.get("picked_up_at")));
        result.put("delivered_at", toIso(row.get("delivered_at")));
        result.put("cancelled_at", toIso(row.get("cancelled_at")));
        return result;
    }

    public Map<String, Object> getOrderTimeline(String orderId) {
        List<Map<String, Object>> events = jdbcTemplate.queryForList("""
                SELECT event_type, metadata::text AS metadata, created_at
                FROM order_events
                WHERE order_id = ?
                ORDER BY created_at ASC, id ASC
                """,
                orderId);

        long expiredOffers = events.stream()
                .filter(e -> "OFFER_EXPIRED".equals(e.get("event_type")))
                .count();

        List<Map<String, Object>> formatted = events.stream().map(e -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("event_type", e.get("event_type"));
            item.put("timestamp", toIso(e.get("created_at")));
            return item;
        }).toList();

        return Map.of(
                "order_id", orderId,
                "expired_offer_count", expiredOffers,
                "events", formatted);
    }

    public Map<String, Object> getRiderEta(String orderId) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                SELECT o.status, o.rider_id, o.delivery_lat, o.delivery_lng,
                       r.lat AS rest_lat, r.lng AS rest_lng
                FROM orders o
                JOIN restaurants r ON r.id = o.restaurant_id
                WHERE o.id = ?
                """,
                orderId);
        if (rows.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found");
        }
        Map<String, Object> row = rows.get(0);
        String status = (String) row.get("status");
        String riderId = (String) row.get("rider_id");
        double restLat = ((Number) row.get("rest_lat")).doubleValue();
        double restLng = ((Number) row.get("rest_lng")).doubleValue();
        double deliveryLat = ((Number) row.get("delivery_lat")).doubleValue();
        double deliveryLng = ((Number) row.get("delivery_lng")).doubleValue();

        Double riderLat = null;
        Double riderLng = null;
        if (riderId != null) {
            Map<Object, Object> loc = redisTemplate.opsForHash().entries(LocationService.RIDER_LOC_PREFIX + riderId);
            if (!loc.isEmpty() && loc.get("lat") != null && loc.get("lng") != null) {
                riderLat = Double.parseDouble(loc.get("lat").toString());
                riderLng = Double.parseDouble(loc.get("lng").toString());
            }
        }

        long etaSeconds = LocationService.computeEtaSeconds(
                status, riderLat, riderLng, restLat, restLng, deliveryLat, deliveryLng);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("order_id", orderId);
        result.put("status", status);
        result.put("rider_id", riderId);
        result.put("rider_location", riderLat != null ? Map.of("lat", riderLat, "lng", riderLng) : null);
        result.put("eta_seconds", etaSeconds);
        return result;
    }

    public DelayClassification classifyDelay(
            Map<String, Object> details,
            Map<String, Object> timeline,
            Map<String, Object> etaInfo) {
        String status = (String) details.get("status");
        Instant now = Instant.now();

        return switch (status) {
            case "CANCELLED" -> DelayClassification.CANCELLED;
            case "PLACED" -> DelayClassification.PAYMENT_PENDING;
            case "ACCEPTED" -> {
                Instant createdAt = Instant.parse((String) details.get("created_at"));
                yield Duration.between(createdAt, now).toMinutes() > 15
                        ? DelayClassification.RESTAURANT_PREP_DELAY
                        : DelayClassification.NONE;
            }
            case "READY" -> {
                if (details.get("rider_id") == null) {
                    long expiredCount = ((Number) timeline.get("expired_offer_count")).longValue();
                    String readyAtStr = (String) details.get("ready_at");
                    boolean waitingLong = readyAtStr != null
                            && Duration.between(Instant.parse(readyAtStr), now).toMinutes() > 3;
                    if (expiredCount >= 2 || waitingLong) {
                        yield DelayClassification.RIDER_DISPATCH_DELAY;
                    }
                }
                yield DelayClassification.NONE;
            }
            case "PICKED_UP" -> {
                String pickedUpStr = (String) details.get("picked_up_at");
                long etaSeconds = ((Number) etaInfo.get("eta_seconds")).longValue();
                if (pickedUpStr != null) {
                    long elapsedSeconds = Duration.between(Instant.parse(pickedUpStr), now).getSeconds();
                    if (elapsedSeconds > etaSeconds + 300) {
                        yield DelayClassification.TRANSIT_DELAY;
                    }
                }
                yield DelayClassification.NONE;
            }
            default -> DelayClassification.NONE;
        };
    }

    private String toIso(Object ts) {
        if (ts instanceof Timestamp t) {
            return t.toInstant().toString();
        }
        return ts != null ? ts.toString() : null;
    }
}

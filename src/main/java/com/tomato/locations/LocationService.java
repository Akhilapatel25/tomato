package com.tomato.locations;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.auth.AuthPrincipal;
import com.tomato.common.error.ApiException;
import com.tomato.orders.OrderDispatchPublisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class LocationService {

    public static final String RIDERS_GEO_KEY = "riders:geo";
    public static final String RIDER_HEARTBEAT_PREFIX = "rider:hb:";
    public static final String RIDER_LOC_PREFIX = "rider:loc:";
    private static final double URBAN_SPEED_MPS = 6.94; // ~25 km/h

    private static final Logger log = LoggerFactory.getLogger(LocationService.class);

    private final StringRedisTemplate redisTemplate;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final long offlineSeconds;

    public LocationService(
            StringRedisTemplate redisTemplate,
            JdbcTemplate jdbcTemplate,
            ObjectMapper objectMapper,
            @Value("${tomato.dispatch.rider-offline-seconds:60}") long offlineSeconds) {
        this.redisTemplate = redisTemplate;
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.offlineSeconds = offlineSeconds;
    }

    public void recordLocation(String riderId, double lat, double lng, AuthPrincipal principal) {
        if (!principal.isAdmin() && !("rider".equalsIgnoreCase(principal.role()) && principal.actorId().equals(riderId))) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Cannot update location for another rider");
        }

        int updated = jdbcTemplate.update(
                "UPDATE riders SET status = 'ONLINE', last_seen_at = NOW() WHERE id = ?",
                riderId);
        if (updated == 0) {
            throw new ApiException(HttpStatus.NOT_FOUND, "RIDER_NOT_FOUND", "Rider not found");
        }

        redisTemplate.opsForGeo().add(RIDERS_GEO_KEY, new Point(lng, lat), riderId);
        redisTemplate.opsForValue().set(RIDER_HEARTBEAT_PREFIX + riderId, "1", Duration.ofSeconds(offlineSeconds));
        redisTemplate.opsForHash().putAll(RIDER_LOC_PREFIX + riderId, Map.of(
                "lat", String.valueOf(lat),
                "lng", String.valueOf(lng),
                "updated_at", Instant.now().toString()));

        publishActiveOrderLocations(riderId, lat, lng);
    }

    @Scheduled(fixedDelay = 15000)
    public void sweepOfflineRiders() {
        List<String> staleRiderIds = jdbcTemplate.queryForList("""
                SELECT id FROM riders
                WHERE status = 'ONLINE'
                  AND last_seen_at < NOW() - (? * INTERVAL '1 second')
                """,
                String.class, offlineSeconds);

        for (String riderId : staleRiderIds) {
            Boolean alive = redisTemplate.hasKey(RIDER_HEARTBEAT_PREFIX + riderId);
            if (!Boolean.TRUE.equals(alive)) {
                jdbcTemplate.update("UPDATE riders SET status = 'OFFLINE' WHERE id = ?", riderId);
                redisTemplate.opsForGeo().remove(RIDERS_GEO_KEY, riderId);
            }
        }
    }

    private void publishActiveOrderLocations(String riderId, double riderLat, double riderLng) {
        List<Map<String, Object>> activeOrders = jdbcTemplate.queryForList("""
                SELECT o.id, o.status, o.delivery_lat, o.delivery_lng, r.lat AS rest_lat, r.lng AS rest_lng
                FROM orders o
                JOIN restaurants r ON r.id = o.restaurant_id
                WHERE o.rider_id = ?
                  AND o.status IN ('ACCEPTED', 'READY', 'PICKED_UP')
                """,
                riderId);

        for (Map<String, Object> row : activeOrders) {
            String orderId = (String) row.get("id");
            String status = (String) row.get("status");
            double deliveryLat = ((Number) row.get("delivery_lat")).doubleValue();
            double deliveryLng = ((Number) row.get("delivery_lng")).doubleValue();
            double restLat = ((Number) row.get("rest_lat")).doubleValue();
            double restLng = ((Number) row.get("rest_lng")).doubleValue();

            long etaSeconds = computeEtaSeconds(status, riderLat, riderLng, restLat, restLng, deliveryLat, deliveryLng);

            Map<String, Object> event = new LinkedHashMap<>();
            event.put("event", "location_update");
            event.put("order_id", orderId);
            event.put("status", status);
            event.put("rider_id", riderId);
            event.put("rider_location", Map.of("lat", riderLat, "lng", riderLng));
            event.put("eta_seconds", etaSeconds);
            event.put("timestamp", Instant.now().toString());

            try {
                String json = objectMapper.writeValueAsString(event);
                redisTemplate.convertAndSend(OrderDispatchPublisher.TRACK_CHANNEL_PREFIX + orderId, json);
            } catch (JsonProcessingException e) {
                log.warn("Failed to publish location update for order {}", orderId, e);
            }
        }
    }

    public static long computeEtaSeconds(
            String status,
            Double riderLat, Double riderLng,
            double restLat, double restLng,
            double deliveryLat, double deliveryLng) {
        if ("DELIVERED".equals(status) || "CANCELLED".equals(status)) {
            return 0L;
        }
        double meters;
        if ("PICKED_UP".equals(status) && riderLat != null && riderLng != null) {
            meters = haversineMeters(riderLat, riderLng, deliveryLat, deliveryLng);
        } else if (riderLat != null && riderLng != null) {
            meters = haversineMeters(riderLat, riderLng, restLat, restLng)
                    + haversineMeters(restLat, restLng, deliveryLat, deliveryLng);
        } else {
            meters = haversineMeters(restLat, restLng, deliveryLat, deliveryLng);
            return Math.round(meters / URBAN_SPEED_MPS) + 300L;
        }
        return Math.max(30L, Math.round(meters / URBAN_SPEED_MPS));
    }

    public static double haversineMeters(double lat1, double lng1, double lat2, double lng2) {
        double earthRadiusMeters = 6_371_000.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
        return earthRadiusMeters * c;
    }
}

package com.tomato.tracking;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.auth.AuthPrincipal;
import com.tomato.common.error.ApiException;
import com.tomato.locations.LocationService;
import com.tomato.orders.OrderDispatchPublisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

@Service
public class TrackingService implements MessageListener {

    private static final Logger log = LoggerFactory.getLogger(TrackingService.class);
    private static final long EMITTER_TIMEOUT_MS = 30 * 60 * 1000L;

    private final JdbcTemplate jdbcTemplate;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> emitters = new ConcurrentHashMap<>();

    public TrackingService(
            JdbcTemplate jdbcTemplate,
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    public SseEmitter subscribe(String orderId, AuthPrincipal principal) {
        Map<String, Object> snapshot = buildSnapshotAndAuthorize(orderId, principal);

        SseEmitter emitter = new SseEmitter(EMITTER_TIMEOUT_MS);
        emitters.computeIfAbsent(orderId, k -> new CopyOnWriteArrayList<>()).add(emitter);

        Runnable cleanup = () -> removeEmitter(orderId, emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ex -> cleanup.run());

        try {
            emitter.send(SseEmitter.event()
                    .name("snapshot")
                    .data(objectMapper.writeValueAsString(snapshot)));
        } catch (IOException e) {
            cleanup.run();
        }
        return emitter;
    }

    @Override
    public void onMessage(Message message, byte[] pattern) {
        String channel = new String(message.getChannel(), StandardCharsets.UTF_8);
        if (!channel.startsWith(OrderDispatchPublisher.TRACK_CHANNEL_PREFIX)) {
            return;
        }
        String orderId = channel.substring(OrderDispatchPublisher.TRACK_CHANNEL_PREFIX.length());
        List<SseEmitter> list = emitters.get(orderId);
        if (list == null || list.isEmpty()) {
            return;
        }
        String payload = new String(message.getBody(), StandardCharsets.UTF_8);
        for (SseEmitter emitter : list) {
            try {
                emitter.send(SseEmitter.event().name("update").data(payload));
            } catch (Exception e) {
                removeEmitter(orderId, emitter);
            }
        }
    }

    @Scheduled(fixedDelay = 15000)
    public void sendHeartbeats() {
        emitters.forEach((orderId, list) -> {
            for (SseEmitter emitter : list) {
                try {
                    emitter.send(SseEmitter.event().name("ping").data("{\"ts\":\"" + Instant.now() + "\"}"));
                } catch (Exception e) {
                    removeEmitter(orderId, emitter);
                }
            }
        });
    }

    private Map<String, Object> buildSnapshotAndAuthorize(String orderId, AuthPrincipal principal) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                SELECT o.id, o.customer_id, o.status, o.rider_id, o.delivery_lat, o.delivery_lng,
                       r.lat AS rest_lat, r.lng AS rest_lng
                FROM orders o
                JOIN restaurants r ON r.id = o.restaurant_id
                WHERE o.id = ?
                """,
                orderId);
        if (rows.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found");
        }
        Map<String, Object> order = rows.get(0);
        String customerId = (String) order.get("customer_id");
        if (!principal.isAdmin() && !principal.actorId().equals(customerId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Access denied for tracking order " + orderId);
        }

        String status = (String) order.get("status");
        String riderId = (String) order.get("rider_id");
        double restLat = ((Number) order.get("rest_lat")).doubleValue();
        double restLng = ((Number) order.get("rest_lng")).doubleValue();
        double deliveryLat = ((Number) order.get("delivery_lat")).doubleValue();
        double deliveryLng = ((Number) order.get("delivery_lng")).doubleValue();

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

        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("event", "snapshot");
        snapshot.put("order_id", orderId);
        snapshot.put("status", status);
        snapshot.put("rider_id", riderId);
        snapshot.put("rider_location", riderLat != null ? Map.of("lat", riderLat, "lng", riderLng) : null);
        snapshot.put("eta_seconds", etaSeconds);
        snapshot.put("timestamp", Instant.now().toString());
        return snapshot;
    }

    private void removeEmitter(String orderId, SseEmitter emitter) {
        CopyOnWriteArrayList<SseEmitter> list = emitters.get(orderId);
        if (list != null) {
            list.remove(emitter);
            if (list.isEmpty()) {
                emitters.remove(orderId, list);
            }
        }
        log.debug("Removed SSE emitter for order {}", orderId);
    }
}

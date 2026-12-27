package com.tomato.dispatch;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.locations.LocationService;
import com.tomato.orders.OrderDispatchPublisher;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.geo.Circle;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Metrics;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Component
public class DispatchWorker {

    public static final String DISPATCH_RETRY_ZSET = "dispatch:retry";
    private static final double[] SEARCH_RADII_KM = {3.0, 8.0, 25.0};

    private static final Logger log = LoggerFactory.getLogger(DispatchWorker.class);

    private final StringRedisTemplate redisTemplate;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final long offerTimeoutSeconds;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "dispatch-worker");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean running = true;

    public DispatchWorker(
            StringRedisTemplate redisTemplate,
            JdbcTemplate jdbcTemplate,
            ObjectMapper objectMapper,
            @Value("${tomato.dispatch.offer-timeout-seconds:30}") long offerTimeoutSeconds) {
        this.redisTemplate = redisTemplate;
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.offerTimeoutSeconds = offerTimeoutSeconds;
    }

    @PostConstruct
    public void start() {
        executor.submit(this::pollLoop);
    }

    @PreDestroy
    public void stop() {
        running = false;
        executor.shutdownNow();
    }

    private void pollLoop() {
        while (running && !Thread.currentThread().isInterrupted()) {
            try {
                String orderId = redisTemplate.opsForList()
                        .rightPop(OrderDispatchPublisher.DISPATCH_QUEUE_KEY, Duration.ofSeconds(2));
                if (orderId != null) {
                    dispatchOrder(orderId);
                }
            } catch (Exception e) {
                if (running) {
                    log.warn("Dispatch worker error: {}", e.getMessage());
                    try {
                        Thread.sleep(500);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
    }

    @Scheduled(fixedDelay = 1000)
    public void promoteRetryQueue() {
        long nowMs = Instant.now().toEpochMilli();
        Set<String> dueOrders = redisTemplate.opsForZSet().rangeByScore(DISPATCH_RETRY_ZSET, 0, nowMs, 0, 100);
        if (dueOrders == null || dueOrders.isEmpty()) {
            return;
        }
        for (String orderId : dueOrders) {
            Long removed = redisTemplate.opsForZSet().remove(DISPATCH_RETRY_ZSET, orderId);
            if (removed != null && removed > 0) {
                redisTemplate.opsForList().leftPush(OrderDispatchPublisher.DISPATCH_QUEUE_KEY, orderId);
            }
        }
    }

    public void dispatchOrder(String orderId) {
        List<Map<String, Object>> orders = jdbcTemplate.queryForList("""
                SELECT o.id, o.status, o.rider_id, o.delivery_lat, o.delivery_lng,
                       r.lat AS rest_lat, r.lng AS rest_lng
                FROM orders o
                JOIN restaurants r ON r.id = o.restaurant_id
                WHERE o.id = ?
                """,
                orderId);

        if (orders.isEmpty()) {
            return;
        }
        Map<String, Object> order = orders.get(0);
        if (!"READY".equals(order.get("status")) || order.get("rider_id") != null) {
            return;
        }

        Integer pendingCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM dispatch_offers WHERE order_id = ? AND status = 'PENDING'",
                Integer.class, orderId);
        if (pendingCount != null && pendingCount > 0) {
            return;
        }

        double restLat = ((Number) order.get("rest_lat")).doubleValue();
        double restLng = ((Number) order.get("rest_lng")).doubleValue();
        double deliveryLat = ((Number) order.get("delivery_lat")).doubleValue();
        double deliveryLng = ((Number) order.get("delivery_lng")).doubleValue();

        Set<String> recentlyTried = new HashSet<>(jdbcTemplate.queryForList("""
                SELECT rider_id FROM dispatch_offers
                WHERE order_id = ?
                  AND status IN ('EXPIRED', 'REJECTED')
                  AND created_at > NOW() - INTERVAL '120 seconds'
                """,
                String.class, orderId));

        String selectedRiderId = findBestRider(restLat, restLng, deliveryLat, deliveryLng, recentlyTried);
        if (selectedRiderId == null && !recentlyTried.isEmpty()) {
            // Fall back to any available rider if all nearby riders were already tried
            selectedRiderId = findBestRider(restLat, restLng, deliveryLat, deliveryLng, Set.of());
        }

        if (selectedRiderId == null) {
            long retryAt = Instant.now().plusSeconds(3).toEpochMilli();
            redisTemplate.opsForZSet().add(DISPATCH_RETRY_ZSET, orderId, retryAt);
            return;
        }

        double surgeMultiplier = computeSurgeMultiplier();
        String offerId = "off_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        try {
            jdbcTemplate.update("""
                    INSERT INTO dispatch_offers (id, order_id, rider_id, status, expires_at)
                    VALUES (?, ?, ?, 'PENDING', NOW() + (? * INTERVAL '1 second'))
                    """,
                    offerId, orderId, selectedRiderId, offerTimeoutSeconds);

            jdbcTemplate.update(
                    "INSERT INTO order_events (order_id, event_type, metadata) VALUES (?, 'OFFER_SENT', ?::jsonb)",
                    orderId, toJson(Map.of(
                            "offer_id", offerId,
                            "rider_id", selectedRiderId,
                            "surge_multiplier", surgeMultiplier)));
        } catch (DataIntegrityViolationException e) {
            // Another worker or concurrent thread already created a PENDING offer for this order
            log.debug("Concurrent pending offer already exists for order {}", orderId);
        }
    }

    private String findBestRider(
            double restLat, double restLng,
            double deliveryLat, double deliveryLng,
            Set<String> excludedRiders) {
        String batchCandidate = null;
        for (double radiusKm : SEARCH_RADII_KM) {
            GeoResults<RedisGeoCommands.GeoLocation<String>> results = redisTemplate.opsForGeo().radius(
                    LocationService.RIDERS_GEO_KEY,
                    new Circle(new Point(restLng, restLat), new Distance(radiusKm, Metrics.KILOMETERS)),
                    RedisGeoCommands.GeoRadiusCommandArgs.newGeoRadiusArgs().sortAscending().limit(30));

            if (results == null) {
                continue;
            }
            for (GeoResult<RedisGeoCommands.GeoLocation<String>> geoResult : results) {
                String riderId = geoResult.getContent().getName();
                if (excludedRiders.contains(riderId)) {
                    continue;
                }
                if (!Boolean.TRUE.equals(redisTemplate.hasKey(LocationService.RIDER_HEARTBEAT_PREFIX + riderId))) {
                    continue;
                }
                List<Map<String, Object>> riderRows = jdbcTemplate.queryForList(
                        "SELECT capacity, active_orders_count FROM riders WHERE id = ?",
                        riderId);
                if (riderRows.isEmpty()) {
                    continue;
                }
                int capacity = ((Number) riderRows.get(0).get("capacity")).intValue();
                int active = ((Number) riderRows.get(0).get("active_orders_count")).intValue();
                if (active == 0 && capacity > 0) {
                    return riderId;
                }
                if (active < capacity && batchCandidate == null
                        && isRouteBatchCompatible(riderId, restLat, restLng, deliveryLat, deliveryLng)) {
                    batchCandidate = riderId;
                }
            }
            if (batchCandidate != null) {
                return batchCandidate;
            }
        }
        return null;
    }

    private boolean isRouteBatchCompatible(
            String riderId,
            double newRestLat, double newRestLng,
            double newDelLat, double newDelLng) {
        List<Map<String, Object>> activeOrders = jdbcTemplate.queryForList("""
                SELECT o.delivery_lat, o.delivery_lng, r.lat AS rest_lat, r.lng AS rest_lng
                FROM orders o
                JOIN restaurants r ON r.id = o.restaurant_id
                WHERE o.rider_id = ?
                  AND o.status IN ('READY', 'PICKED_UP')
                LIMIT 1
                """,
                riderId);
        if (activeOrders.isEmpty()) {
            return true;
        }
        Map<String, Object> existing = activeOrders.get(0);
        double exRestLat = ((Number) existing.get("rest_lat")).doubleValue();
        double exRestLng = ((Number) existing.get("rest_lng")).doubleValue();
        double exDelLat = ((Number) existing.get("delivery_lat")).doubleValue();
        double exDelLng = ((Number) existing.get("delivery_lng")).doubleValue();

        double restDetourMeters = LocationService.haversineMeters(exRestLat, exRestLng, newRestLat, newRestLng);
        double delDetourMeters = LocationService.haversineMeters(exDelLat, exDelLng, newDelLat, newDelLng);
        return restDetourMeters <= 2000.0 && delDetourMeters <= 2000.0;
    }

    private double computeSurgeMultiplier() {
        Integer readyUnassigned = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM orders WHERE status = 'READY' AND rider_id IS NULL",
                Integer.class);
        Integer availableRiders = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM riders WHERE status = 'ONLINE' AND active_orders_count < capacity",
                Integer.class);
        double demand = readyUnassigned != null ? readyUnassigned : 0;
        double supply = Math.max(availableRiders != null ? availableRiders : 1, 1);
        double ratio = demand / supply;
        if (ratio <= 1.5) {
            return 1.0;
        }
        return Math.min(2.5, Math.round((1.0 + (ratio - 1.5) * 0.25) * 100.0) / 100.0);
    }

    private String toJson(Map<String, Object> map) {
        try {
            return objectMapper.writeValueAsString(map);
        } catch (JsonProcessingException e) {
            return "{}";
        }
    }
}

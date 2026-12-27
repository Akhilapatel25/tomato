package com.tomato;

import com.tomato.auth.AuthPrincipal;
import com.tomato.dispatch.DispatchWorker;
import com.tomato.eval.EvalDtos.EvalActorsRequest;
import com.tomato.eval.EvalDtos.EvalActorsResponse;
import com.tomato.eval.EvalDtos.Near;
import com.tomato.eval.EvalService;
import com.tomato.locations.LocationService;
import com.tomato.orders.OrderDtos.CreateOrderRequest;
import com.tomato.orders.OrderDtos.OrderResponse;
import com.tomato.orders.OrderService;
import com.tomato.orders.OrderStatus;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class LocationOfflineTest extends IntegrationTestBase {

    @Autowired
    private EvalService evalService;

    @Autowired
    private LocationService locationService;

    @Autowired
    private OrderService orderService;

    @Autowired
    private DispatchWorker dispatchWorker;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void riderGoesOnlineOnPingAndOfflineAfterHeartbeatExpires() {
        EvalActorsResponse actors = evalService.seedActors(
                new EvalActorsRequest(1, 1, 1, new Near(12.9716, 77.5946), 2));
        String riderId = actors.riders().get(0).id();
        String restId = actors.restaurants().get(0).id();
        String custId = actors.customers().get(0).id();

        // Ping puts rider in Redis GEO + heartbeat TTL
        locationService.recordLocation(riderId, 12.9716, 77.5946, new AuthPrincipal(riderId, "rider"));
        assertThat(redisTemplate.hasKey(LocationService.RIDER_HEARTBEAT_PREFIX + riderId)).isTrue();
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM riders WHERE id = ?", String.class, riderId))
                .isEqualTo("ONLINE");

        // Simulate expired heartbeat (>60s silent)
        redisTemplate.delete(LocationService.RIDER_HEARTBEAT_PREFIX + riderId);
        jdbcTemplate.update(
                "UPDATE riders SET last_seen_at = NOW() - INTERVAL '90 seconds' WHERE id = ?", riderId);

        // Dispatch must exclude silent rider
        OrderResponse order = orderService.createOrder(
                new AuthPrincipal(custId, "customer"),
                "idem-" + UUID.randomUUID(),
                new CreateOrderRequest(restId, List.of(), 300, 12.9716, 77.5946)).body();
        jdbcTemplate.update("UPDATE orders SET status = 'ACCEPTED', payment_status = 'PAID' WHERE id = ?", order.id());
        orderService.transitionStatus(order.id(), OrderStatus.READY, new AuthPrincipal(restId, "restaurant"));

        dispatchWorker.dispatchOrder(order.id());
        Integer offerCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM dispatch_offers WHERE order_id = ? AND rider_id = ?",
                Integer.class, order.id(), riderId);
        assertThat(offerCount).isZero();

        // Offline sweep marks rider OFFLINE
        locationService.sweepOfflineRiders();
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM riders WHERE id = ?", String.class, riderId))
                .isEqualTo("OFFLINE");
    }
}

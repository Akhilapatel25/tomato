package com.tomato;

import com.tomato.auth.AuthPrincipal;
import com.tomato.common.error.ApiException;
import com.tomato.dispatch.DispatchService;
import com.tomato.eval.EvalDtos.EvalActorsRequest;
import com.tomato.eval.EvalDtos.EvalActorsResponse;
import com.tomato.eval.EvalDtos.Near;
import com.tomato.eval.EvalService;
import com.tomato.orders.OrderDtos.CreateOrderRequest;
import com.tomato.orders.OrderDtos.OrderResponse;
import com.tomato.orders.OrderService;
import com.tomato.orders.OrderStatus;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DispatchConcurrencyTest extends IntegrationTestBase {

    @Autowired
    private EvalService evalService;

    @Autowired
    private OrderService orderService;

    @Autowired
    private DispatchService dispatchService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void concurrentAcceptOnSameOfferAllowsExactlyOneWinner() throws Exception {
        EvalActorsResponse actors = evalService.seedActors(
                new EvalActorsRequest(1, 1, 1, new Near(12.9716, 77.5946), 2));
        String riderId = actors.riders().get(0).id();
        String restId = actors.restaurants().get(0).id();
        String custId = actors.customers().get(0).id();

        OrderResponse order = createReadyOrder(custId, restId);
        String offerId = insertOffer(order.id(), riderId, 30);

        int threads = 5;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger successes = new AtomicInteger(0);
        AtomicInteger conflicts = new AtomicInteger(0);

        List<Future<?>> futures = new ArrayList<>();
        AuthPrincipal riderPrincipal = new AuthPrincipal(riderId, "rider");
        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                start.await();
                try {
                    dispatchService.acceptOffer(riderId, offerId, riderPrincipal);
                    successes.incrementAndGet();
                } catch (ApiException ex) {
                    if (ex.getStatus() == HttpStatus.CONFLICT) {
                        conflicts.incrementAndGet();
                    }
                }
                return null;
            }));
        }

        ready.await();
        start.countDown();
        for (Future<?> f : futures) {
            f.get();
        }
        pool.shutdown();

        assertThat(successes.get()).isEqualTo(1);
        assertThat(conflicts.get()).isEqualTo(threads - 1);

        String assignedRider = jdbcTemplate.queryForObject(
                "SELECT rider_id FROM orders WHERE id = ?", String.class, order.id());
        assertThat(assignedRider).isEqualTo(riderId);
    }

    @Test
    void concurrentAcceptsRespectRiderCapacity() throws Exception {
        EvalActorsResponse actors = evalService.seedActors(
                new EvalActorsRequest(1, 1, 1, new Near(12.9716, 77.5946), 2));
        String riderId = actors.riders().get(0).id();
        String restId = actors.restaurants().get(0).id();
        String custId = actors.customers().get(0).id();

        List<String> offerIds = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            OrderResponse order = createReadyOrder(custId, restId);
            offerIds.add(insertOffer(order.id(), riderId, 30));
        }

        ExecutorService pool = Executors.newFixedThreadPool(3);
        CountDownLatch ready = new CountDownLatch(3);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger successes = new AtomicInteger(0);
        AtomicInteger conflicts = new AtomicInteger(0);

        List<Future<?>> futures = new ArrayList<>();
        AuthPrincipal riderPrincipal = new AuthPrincipal(riderId, "rider");
        for (String offerId : offerIds) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                start.await();
                try {
                    dispatchService.acceptOffer(riderId, offerId, riderPrincipal);
                    successes.incrementAndGet();
                } catch (ApiException ex) {
                    if (ex.getStatus() == HttpStatus.CONFLICT) {
                        conflicts.incrementAndGet();
                    }
                }
                return null;
            }));
        }

        ready.await();
        start.countDown();
        for (Future<?> f : futures) {
            f.get();
        }
        pool.shutdown();

        assertThat(successes.get()).isEqualTo(2);
        assertThat(conflicts.get()).isEqualTo(1);
        Integer activeCount = jdbcTemplate.queryForObject(
                "SELECT active_orders_count FROM riders WHERE id = ?", Integer.class, riderId);
        assertThat(activeCount).isEqualTo(2);
    }

    @Test
    void acceptAfterTimeoutIsRejected() {
        EvalActorsResponse actors = evalService.seedActors(
                new EvalActorsRequest(1, 1, 1, new Near(12.9716, 77.5946), 2));
        String riderId = actors.riders().get(0).id();
        String restId = actors.restaurants().get(0).id();
        String custId = actors.customers().get(0).id();

        OrderResponse order = createReadyOrder(custId, restId);
        String offerId = insertOffer(order.id(), riderId, -5);

        assertThatThrownBy(() -> dispatchService.acceptOffer(riderId, offerId, new AuthPrincipal(riderId, "rider")))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("expired");
    }

    private OrderResponse createReadyOrder(String custId, String restId) {
        OrderResponse created = orderService.createOrder(
                new AuthPrincipal(custId, "customer"),
                "idem-" + UUID.randomUUID(),
                new CreateOrderRequest(restId, List.of(), 500, 12.97, 77.59)).body();
        jdbcTemplate.update("UPDATE orders SET status = 'ACCEPTED', payment_status = 'PAID' WHERE id = ?", created.id());
        return orderService.transitionStatus(created.id(), OrderStatus.READY, new AuthPrincipal(restId, "restaurant"));
    }

    private String insertOffer(String orderId, String riderId, int expiresOffsetSeconds) {
        String offerId = "off_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        jdbcTemplate.update("""
                INSERT INTO dispatch_offers (id, order_id, rider_id, status, expires_at)
                VALUES (?, ?, ?, 'PENDING', NOW() + (? * INTERVAL '1 second'))
                """,
                offerId, orderId, riderId, expiresOffsetSeconds);
        return offerId;
    }
}

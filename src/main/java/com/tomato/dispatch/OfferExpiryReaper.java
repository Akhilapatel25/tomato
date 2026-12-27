package com.tomato.dispatch;

import com.tomato.orders.OrderDispatchPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Component
public class OfferExpiryReaper {

    private final JdbcTemplate jdbcTemplate;
    private final OrderDispatchPublisher publisher;

    public OfferExpiryReaper(JdbcTemplate jdbcTemplate, OrderDispatchPublisher publisher) {
        this.jdbcTemplate = jdbcTemplate;
        this.publisher = publisher;
    }

    @Scheduled(fixedDelay = 1000)
    @Transactional
    public void expireTimedOutOffers() {
        List<Map<String, Object>> expired = jdbcTemplate.queryForList("""
                SELECT id, order_id, rider_id
                FROM dispatch_offers
                WHERE status = 'PENDING'
                  AND expires_at <= NOW()
                ORDER BY expires_at ASC
                LIMIT 100
                FOR UPDATE SKIP LOCKED
                """);

        if (expired.isEmpty()) {
            return;
        }

        List<String> orderIdsToRequeue = new ArrayList<>();
        for (Map<String, Object> row : expired) {
            String offerId = (String) row.get("id");
            String orderId = (String) row.get("order_id");

            jdbcTemplate.update("UPDATE dispatch_offers SET status = 'EXPIRED' WHERE id = ?", offerId);
            jdbcTemplate.update(
                    "INSERT INTO order_events (order_id, event_type, metadata) VALUES (?, 'OFFER_EXPIRED', '{}'::jsonb)",
                    orderId);
            orderIdsToRequeue.add(orderId);
        }

        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    orderIdsToRequeue.forEach(publisher::enqueueForDispatch);
                }
            });
        } else {
            orderIdsToRequeue.forEach(publisher::enqueueForDispatch);
        }
    }
}

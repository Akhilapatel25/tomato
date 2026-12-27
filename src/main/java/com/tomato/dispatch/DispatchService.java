package com.tomato.dispatch;

import com.tomato.auth.AuthPrincipal;
import com.tomato.common.error.ApiException;
import com.tomato.dispatch.DispatchDtos.AcceptOfferResponse;
import com.tomato.dispatch.DispatchDtos.OfferItem;
import com.tomato.dispatch.DispatchDtos.RiderOffersResponse;
import com.tomato.orders.OrderDispatchPublisher;
import com.tomato.orders.OrderStatus;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;

@Service
public class DispatchService {

    private final JdbcTemplate jdbcTemplate;
    private final OrderDispatchPublisher publisher;

    public DispatchService(JdbcTemplate jdbcTemplate, OrderDispatchPublisher publisher) {
        this.jdbcTemplate = jdbcTemplate;
        this.publisher = publisher;
    }

    public RiderOffersResponse getOffersForRider(String riderId, AuthPrincipal principal) {
        authorizeRider(riderId, principal);
        List<OfferItem> offers = jdbcTemplate.query("""
                SELECT id, order_id
                FROM dispatch_offers
                WHERE rider_id = ?
                  AND status = 'PENDING'
                  AND expires_at > NOW()
                ORDER BY created_at ASC
                """,
                (rs, rowNum) -> new OfferItem(rs.getString("id"), rs.getString("order_id")),
                riderId);
        return new RiderOffersResponse(offers);
    }

    @Transactional(noRollbackFor = ApiException.class)
    public AcceptOfferResponse acceptOffer(String riderId, String offerId, AuthPrincipal principal) {
        authorizeRider(riderId, principal);

        List<Map<String, Object>> offerRows = jdbcTemplate.queryForList("""
                SELECT id, order_id, rider_id, status, expires_at
                FROM dispatch_offers
                WHERE id = ? AND rider_id = ?
                FOR UPDATE
                """,
                offerId, riderId);

        if (offerRows.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "OFFER_NOT_FOUND", "Dispatch offer not found");
        }

        Map<String, Object> offer = offerRows.get(0);
        String orderId = (String) offer.get("order_id");
        String offerStatus = (String) offer.get("status");
        Instant expiresAt = ((Timestamp) offer.get("expires_at")).toInstant();

        if (!"PENDING".equals(offerStatus)) {
            throw new ApiException(HttpStatus.CONFLICT, "OFFER_NOT_PENDING",
                    "Offer is already in state " + offerStatus);
        }

        if (expiresAt.isBefore(Instant.now())) {
            jdbcTemplate.update("UPDATE dispatch_offers SET status = 'EXPIRED' WHERE id = ?", offerId);
            jdbcTemplate.update(
                    "INSERT INTO order_events (order_id, event_type, metadata) VALUES (?, 'OFFER_EXPIRED', '{}'::jsonb)",
                    orderId);
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        publisher.enqueueForDispatch(orderId);
                    }
                });
            } else {
                publisher.enqueueForDispatch(orderId);
            }
            throw new ApiException(HttpStatus.CONFLICT, "OFFER_EXPIRED", "Dispatch offer has expired");
        }

        List<Map<String, Object>> orderRows = jdbcTemplate.queryForList(
                "SELECT status, rider_id FROM orders WHERE id = ? FOR UPDATE",
                orderId);
        if (orderRows.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found");
        }
        Map<String, Object> order = orderRows.get(0);
        if (!"READY".equals(order.get("status")) || order.get("rider_id") != null) {
            jdbcTemplate.update("UPDATE dispatch_offers SET status = 'SUPERSEDED' WHERE id = ?", offerId);
            throw new ApiException(HttpStatus.CONFLICT, "ORDER_ALREADY_ASSIGNED",
                    "Order is no longer available for assignment");
        }

        List<Map<String, Object>> riderRows = jdbcTemplate.queryForList(
                "SELECT capacity, active_orders_count FROM riders WHERE id = ? FOR UPDATE",
                riderId);
        if (riderRows.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "RIDER_NOT_FOUND", "Rider not found");
        }
        int capacity = ((Number) riderRows.get(0).get("capacity")).intValue();
        int activeCount = ((Number) riderRows.get(0).get("active_orders_count")).intValue();
        if (activeCount >= capacity) {
            throw new ApiException(HttpStatus.CONFLICT, "RIDER_AT_CAPACITY",
                    "Rider has reached maximum active order capacity");
        }

        jdbcTemplate.update("UPDATE dispatch_offers SET status = 'ACCEPTED' WHERE id = ?", offerId);
        jdbcTemplate.update(
                "UPDATE orders SET rider_id = ?, updated_at = NOW(), version = version + 1 WHERE id = ?",
                riderId, orderId);
        jdbcTemplate.update(
                "UPDATE riders SET active_orders_count = active_orders_count + 1 WHERE id = ?",
                riderId);
        jdbcTemplate.update(
                "INSERT INTO order_events (order_id, event_type, metadata) VALUES (?, 'RIDER_ASSIGNED', '{}'::jsonb)",
                orderId);

        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    publisher.publishStatusUpdate(orderId, OrderStatus.READY, riderId);
                }
            });
        } else {
            publisher.publishStatusUpdate(orderId, OrderStatus.READY, riderId);
        }

        return new AcceptOfferResponse(offerId, orderId, riderId, "ACCEPTED");
    }

    private void authorizeRider(String riderId, AuthPrincipal principal) {
        if (!principal.isAdmin() && !("rider".equalsIgnoreCase(principal.role()) && principal.actorId().equals(riderId))) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Access denied for rider " + riderId);
        }
    }
}

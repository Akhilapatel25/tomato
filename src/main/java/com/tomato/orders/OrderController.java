package com.tomato.orders;

import com.tomato.auth.AuthPrincipal;
import com.tomato.orders.OrderDtos.CreateOrderRequest;
import com.tomato.orders.OrderDtos.OrderResponse;
import com.tomato.orders.OrderDtos.UpdateStatusRequest;
import com.tomato.orders.OrderService.OrderCreationResult;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/orders")
public class OrderController {

    private final OrderService orderService;

    public OrderController(OrderService orderService) {
        this.orderService = orderService;
    }

    @PostMapping
    public ResponseEntity<OrderResponse> createOrder(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody CreateOrderRequest request) {
        OrderCreationResult result = orderService.createOrder(principal, idempotencyKey, request);
        return ResponseEntity.status(result.statusCode()).body(result.body());
    }

    @GetMapping("/{id}")
    public ResponseEntity<OrderResponse> getOrder(
            @PathVariable String id,
            @AuthenticationPrincipal AuthPrincipal principal) {
        return ResponseEntity.ok(orderService.getOrder(id, principal));
    }

    @PostMapping("/{id}/status")
    public ResponseEntity<OrderResponse> updateStatus(
            @PathVariable String id,
            @AuthenticationPrincipal AuthPrincipal principal,
            @Valid @RequestBody UpdateStatusRequest request) {
        return ResponseEntity.ok(orderService.transitionStatus(id, request.status(), principal));
    }
}

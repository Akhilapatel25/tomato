package com.tomato.orders;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class OrderDtos {

    private OrderDtos() {
    }

    public record CreateOrderRequest(
            @JsonProperty("restaurant_id") @NotBlank String restaurantId,
            List<Map<String, Object>> items,
            @NotNull @Min(0) Integer total,
            @JsonProperty("delivery_lat") @NotNull @Min(-90) @Max(90) Double deliveryLat,
            @JsonProperty("delivery_lng") @NotNull @Min(-180) @Max(180) Double deliveryLng) {
    }

    public record UpdateStatusRequest(@NotNull OrderStatus status) {
    }

    public record OrderResponse(
            String id,
            OrderStatus status,
            int total,
            @JsonProperty("customer_id") String customerId,
            @JsonProperty("restaurant_id") String restaurantId,
            @JsonProperty("rider_id") String riderId,
            @JsonProperty("payment_status") String paymentStatus,
            @JsonProperty("delivery_lat") double deliveryLat,
            @JsonProperty("delivery_lng") double deliveryLng,
            @JsonProperty("created_at") Instant createdAt,
            @JsonProperty("updated_at") Instant updatedAt) {
    }
}

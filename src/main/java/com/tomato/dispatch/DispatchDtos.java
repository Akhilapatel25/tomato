package com.tomato.dispatch;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

public final class DispatchDtos {

    private DispatchDtos() {
    }

    public record OfferItem(
            @JsonProperty("offer_id") String offerId,
            @JsonProperty("order_id") String orderId) {
    }

    public record RiderOffersResponse(List<OfferItem> offers) {
    }

    public record AcceptOfferResponse(
            @JsonProperty("offer_id") String offerId,
            @JsonProperty("order_id") String orderId,
            @JsonProperty("rider_id") String riderId,
            String status) {
    }
}

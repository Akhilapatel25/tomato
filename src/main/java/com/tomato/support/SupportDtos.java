package com.tomato.support;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotBlank;

import java.util.List;

public final class SupportDtos {

    private SupportDtos() {
    }

    public record AskSupportRequest(
            @JsonProperty("order_id") @NotBlank String orderId,
            @NotBlank String question) {
    }

    public record AskSupportResponse(
            @JsonProperty("order_id") String orderId,
            String answer,
            @JsonProperty("delay_classification") DelayClassification delayClassification,
            @JsonProperty("tools_used") List<String> toolsUsed) {
    }
}

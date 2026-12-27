package com.tomato.eval;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

import java.util.List;

public final class EvalDtos {

    private EvalDtos() {
    }

    public record Near(
            @NotNull @Min(-90) @Max(90) Double lat,
            @NotNull @Min(-180) @Max(180) Double lng) {
    }

    public record EvalActorsRequest(
            @Min(0) @Max(1000) Integer riders,
            @Min(0) @Max(1000) Integer restaurants,
            @Min(0) @Max(1000) Integer customers,
            @Valid @NotNull Near near,
            @JsonProperty("rider_capacity") @Min(1) @Max(20) Integer riderCapacity) {
    }

    public record RiderActor(String id, String token, int capacity) {
    }

    public record SimpleActor(String id, String token) {
    }

    public record EvalActorsResponse(
            List<RiderActor> riders,
            List<SimpleActor> restaurants,
            List<SimpleActor> customers) {
    }
}

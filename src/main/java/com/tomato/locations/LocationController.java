package com.tomato.locations;

import com.tomato.auth.AuthPrincipal;
import com.tomato.locations.LocationDtos.LocationPingRequest;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/riders")
public class LocationController {

    private final LocationService locationService;

    public LocationController(LocationService locationService) {
        this.locationService = locationService;
    }

    @PostMapping("/{id}/location")
    public ResponseEntity<Map<String, String>> updateLocation(
            @PathVariable String id,
            @AuthenticationPrincipal AuthPrincipal principal,
            @Valid @RequestBody LocationPingRequest request) {
        locationService.recordLocation(id, request.lat(), request.lng(), principal);
        return ResponseEntity.ok(Map.of("status", "ok"));
    }
}

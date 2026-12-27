package com.tomato.dispatch;

import com.tomato.auth.AuthPrincipal;
import com.tomato.dispatch.DispatchDtos.AcceptOfferResponse;
import com.tomato.dispatch.DispatchDtos.RiderOffersResponse;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/riders")
public class DispatchController {

    private final DispatchService dispatchService;

    public DispatchController(DispatchService dispatchService) {
        this.dispatchService = dispatchService;
    }

    @GetMapping("/{id}/offers")
    public ResponseEntity<RiderOffersResponse> getOffers(
            @PathVariable String id,
            @AuthenticationPrincipal AuthPrincipal principal) {
        return ResponseEntity.ok(dispatchService.getOffersForRider(id, principal));
    }

    @PostMapping("/{id}/offers/{offerId}/accept")
    public ResponseEntity<AcceptOfferResponse> acceptOffer(
            @PathVariable String id,
            @PathVariable String offerId,
            @AuthenticationPrincipal AuthPrincipal principal) {
        return ResponseEntity.ok(dispatchService.acceptOffer(id, offerId, principal));
    }
}

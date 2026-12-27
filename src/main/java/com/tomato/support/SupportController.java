package com.tomato.support;

import com.tomato.auth.AuthPrincipal;
import com.tomato.support.SupportDtos.AskSupportRequest;
import com.tomato.support.SupportDtos.AskSupportResponse;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/support")
public class SupportController {

    private final SupportService supportService;

    public SupportController(SupportService supportService) {
        this.supportService = supportService;
    }

    @PostMapping("/ask")
    public ResponseEntity<AskSupportResponse> ask(
            @AuthenticationPrincipal AuthPrincipal principal,
            @Valid @RequestBody AskSupportRequest request) {
        return ResponseEntity.ok(supportService.ask(request.orderId(), request.question(), principal));
    }
}

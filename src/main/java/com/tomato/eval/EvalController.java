package com.tomato.eval;

import com.tomato.common.error.ApiException;
import com.tomato.eval.EvalDtos.EvalActorsRequest;
import com.tomato.eval.EvalDtos.EvalActorsResponse;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/eval")
public class EvalController {

    private final EvalService evalService;
    private final boolean enabled;

    public EvalController(
            EvalService evalService,
            @Value("${tomato.eval.enabled:false}") boolean enabled) {
        this.evalService = evalService;
        this.enabled = enabled;
    }

    @PostMapping("/actors")
    public ResponseEntity<EvalActorsResponse> createActors(@Valid @RequestBody EvalActorsRequest request) {
        if (!enabled) {
            throw new ApiException(HttpStatus.NOT_FOUND, "EVAL_DISABLED", "Eval hooks are disabled");
        }
        return ResponseEntity.ok(evalService.seedActors(request));
    }
}

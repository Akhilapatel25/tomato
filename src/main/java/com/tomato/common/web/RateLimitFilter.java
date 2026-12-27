package com.tomato.common.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.auth.AuthPrincipal;
import com.tomato.common.error.ApiErrorResponse;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;

@Component
public class RateLimitFilter extends OncePerRequestFilter {

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final boolean enabled;
    private final int defaultLimitPerMinute;
    private final int locationLimitPerMinute;

    public RateLimitFilter(
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper,
            @Value("${tomato.rate-limit.enabled:true}") boolean enabled,
            @Value("${tomato.rate-limit.default-per-minute:300}") int defaultLimitPerMinute,
            @Value("${tomato.rate-limit.location-per-minute:120}") int locationLimitPerMinute) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.enabled = enabled;
        this.defaultLimitPerMinute = defaultLimitPerMinute;
        this.locationLimitPerMinute = locationLimitPerMinute;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        String uri = request.getRequestURI();
        if (!enabled || !uri.startsWith("/api/") || uri.startsWith("/api/eval/") || uri.equals("/api/payments/webhook")) {
            filterChain.doFilter(request, response);
            return;
        }

        boolean isLocationPing = uri.endsWith("/location");
        int limit = isLocationPing ? locationLimitPerMinute : defaultLimitPerMinute;
        String bucket = isLocationPing ? "loc" : "api";
        String clientKey = resolveClientKey(request);
        String redisKey = "ratelimit:" + bucket + ":" + clientKey;

        try {
            Long count = redisTemplate.opsForValue().increment(redisKey);
            if (count != null && count == 1L) {
                redisTemplate.expire(redisKey, Duration.ofSeconds(60));
            }
            if (count != null && count > limit) {
                response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
                response.setHeader("Retry-After", "60");
                response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                objectMapper.writeValue(response.getWriter(),
                        ApiErrorResponse.of("RATE_LIMIT_EXCEEDED", "Rate limit exceeded", Map.of("limit", limit)));
                return;
            }
        } catch (Exception ignored) {
            // Fail open if Redis rate-limit check is momentarily unavailable
        }

        filterChain.doFilter(request, response);
    }

    private String resolveClientKey(HttpServletRequest request) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof AuthPrincipal principal) {
            return "actor:" + principal.actorId();
        }
        return "ip:" + (request.getRemoteAddr() != null ? request.getRemoteAddr() : "unknown");
    }
}

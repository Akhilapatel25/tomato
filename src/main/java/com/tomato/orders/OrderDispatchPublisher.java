package com.tomato.orders;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

@Component
public class OrderDispatchPublisher {

    public static final String DISPATCH_QUEUE_KEY = "dispatch:queue";
    public static final String TRACK_CHANNEL_PREFIX = "order:track:";

    private static final Logger log = LoggerFactory.getLogger(OrderDispatchPublisher.class);

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    public OrderDispatchPublisher(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    public void enqueueForDispatch(String orderId) {
        redisTemplate.opsForList().leftPush(DISPATCH_QUEUE_KEY, orderId);
    }

    public void publishStatusUpdate(String orderId, OrderStatus status, String riderId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event", "status_update");
        payload.put("order_id", orderId);
        payload.put("status", status.name());
        payload.put("rider_id", riderId);
        payload.put("timestamp", Instant.now().toString());
        try {
            String json = objectMapper.writeValueAsString(payload);
            redisTemplate.convertAndSend(TRACK_CHANNEL_PREFIX + orderId, json);
        } catch (JsonProcessingException e) {
            log.warn("Failed to serialize status update for order {}", orderId, e);
        }
    }
}

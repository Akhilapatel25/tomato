package com.tomato.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.auth.AuthPrincipal;
import com.tomato.common.error.ApiException;
import com.tomato.support.SupportDtos.AskSupportResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class SupportService {

    private static final Logger log = LoggerFactory.getLogger(SupportService.class);

    private final SupportToolsService toolsService;
    private final ObjectMapper objectMapper;
    private final String apiKey;
    private final String model;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    public SupportService(
            SupportToolsService toolsService,
            ObjectMapper objectMapper,
            @Value("${tomato.ai.api-key:}") String apiKey,
            @Value("${tomato.ai.model:gemini-2.5-flash}") String model) {
        this.toolsService = toolsService;
        this.objectMapper = objectMapper;
        this.apiKey = apiKey;
        this.model = model;
    }

    public AskSupportResponse ask(String orderId, String question, AuthPrincipal principal) {
        Map<String, Object> details = toolsService.getOrderDetails(orderId);
        String customerId = (String) details.get("customer_id");
        if (!principal.isAdmin() && !principal.actorId().equals(customerId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Access denied for order " + orderId);
        }

        Map<String, Object> timeline = toolsService.getOrderTimeline(orderId);
        Map<String, Object> etaInfo = toolsService.getRiderEta(orderId);
        DelayClassification delayClassification = toolsService.classifyDelay(details, timeline, etaInfo);

        List<String> toolsUsed = new ArrayList<>();
        String answer = null;

        if (apiKey != null && !apiKey.isBlank()) {
            answer = callGeminiWithTools(orderId, question, toolsUsed);
        }

        if (answer == null || answer.isBlank()) {
            toolsUsed = List.of("get_order_details", "get_order_timeline", "get_rider_eta");
            answer = buildDeterministicAnswer(details, timeline, etaInfo, delayClassification);
        }

        return new AskSupportResponse(orderId, answer, delayClassification, toolsUsed);
    }

    private String callGeminiWithTools(String orderId, String question, List<String> toolsUsed) {
        try {
            String url = "https://generativelanguage.googleapis.com/v1beta/models/" + model
                    + ":generateContent?key=" + apiKey;

            List<Map<String, Object>> contents = new ArrayList<>();
            contents.add(Map.of("role", "user", "parts", List.of(Map.of(
                    "text", "Order ID: " + orderId + "\nCustomer question: " + question))));

            Map<String, Object> systemInstruction = Map.of(
                    "parts", List.of(Map.of("text",
                            "You are Tomato Live support. Answer ONLY using facts returned by tool calls. "
                                    + "Never invent or guess an order status, rider assignment, or ETA.")));

            List<Map<String, Object>> toolDeclarations = List.of(Map.of(
                    "functionDeclarations", List.of(
                            toolDecl("get_order_details", "Get live order status, payment status, and timestamps"),
                            toolDecl("get_order_timeline", "Get chronological order lifecycle events and expired offer count"),
                            toolDecl("get_rider_eta", "Get assigned rider location and live ETA in seconds"))));

            for (int turn = 0; turn < 4; turn++) {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("systemInstruction", systemInstruction);
                body.put("contents", contents);
                body.put("tools", toolDeclarations);

                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(url))
                        .timeout(Duration.ofSeconds(15))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                        .build();

                HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() >= 400) {
                    log.warn("Gemini API returned {}: {}", resp.statusCode(), resp.body());
                    return null;
                }

                JsonNode root = objectMapper.readTree(resp.body());
                JsonNode candidateContent = root.path("candidates").path(0).path("content");
                JsonNode parts = candidateContent.path("parts");
                if (!parts.isArray() || parts.isEmpty()) {
                    return null;
                }

                List<Map<String, Object>> functionResponses = new ArrayList<>();
                StringBuilder textReply = new StringBuilder();

                for (JsonNode part : parts) {
                    if (part.has("functionCall")) {
                        String fnName = part.path("functionCall").path("name").asText();
                        // Always scope tool execution to the already-authorized orderId (prevents prompt-injection IDOR)
                        Object fnResult = executeTool(fnName, orderId);
                        toolsUsed.add(fnName);
                        functionResponses.add(Map.of("functionResponse", Map.of(
                                "name", fnName,
                                "response", Map.of("result", fnResult))));
                    } else if (part.has("text")) {
                        textReply.append(part.path("text").asText());
                    }
                }

                if (functionResponses.isEmpty()) {
                    return textReply.toString().trim();
                }

                contents.add(objectMapper.convertValue(candidateContent, Map.class));
                contents.add(Map.of("role", "user", "parts", functionResponses));
            }
        } catch (Exception e) {
            log.warn("Gemini tool-calling failed, using deterministic fallback: {}", e.getMessage());
        }
        return null;
    }

    private Map<String, Object> toolDecl(String name, String description) {
        return Map.of(
                "name", name,
                "description", description,
                "parameters", Map.of(
                        "type", "OBJECT",
                        "properties", Map.of("order_id", Map.of("type", "STRING")),
                        "required", List.of("order_id")));
    }

    private Object executeTool(String name, String orderId) {
        return switch (name) {
            case "get_order_details" -> toolsService.getOrderDetails(orderId);
            case "get_order_timeline" -> toolsService.getOrderTimeline(orderId);
            case "get_rider_eta" -> toolsService.getRiderEta(orderId);
            default -> Map.of("error", "Unknown tool: " + name);
        };
    }

    private String buildDeterministicAnswer(
            Map<String, Object> details,
            Map<String, Object> timeline,
            Map<String, Object> etaInfo,
            DelayClassification delay) {
        String status = (String) details.get("status");
        String restaurant = (String) details.get("restaurant_name");
        String riderId = (String) details.get("rider_id");
        long etaSeconds = ((Number) etaInfo.get("eta_seconds")).longValue();
        long expiredOffers = ((Number) timeline.get("expired_offer_count")).longValue();

        StringBuilder sb = new StringBuilder();
        sb.append("Order ").append(details.get("order_id"))
                .append(" from ").append(restaurant)
                .append(" is currently ").append(status).append(".");

        if (riderId != null) {
            sb.append(" Assigned rider: ").append(riderId).append(".");
        } else if (!"DELIVERED".equals(status) && !"CANCELLED".equals(status)) {
            sb.append(" No rider has been assigned yet.");
        }

        if (etaSeconds > 0) {
            long mins = Math.max(1, Math.round(etaSeconds / 60.0));
            sb.append(" Estimated time remaining: ~").append(mins).append(" min (").append(etaSeconds).append("s).");
        }

        switch (delay) {
            case PAYMENT_PENDING -> sb.append(" Reason: payment is still pending confirmation.");
            case RESTAURANT_PREP_DELAY -> sb.append(" Delay reason: restaurant preparation is taking longer than expected.");
            case RIDER_DISPATCH_DELAY -> sb.append(" Delay reason: waiting for an available rider (")
                    .append(expiredOffers).append(" prior offer(s) expired).");
            case TRANSIT_DELAY -> sb.append(" Delay reason: transit is taking longer than the initial ETA.");
            case CANCELLED -> sb.append(" This order has been cancelled.");
            case NONE -> { }
        }
        return sb.toString();
    }
}

package com.tomato;

import com.tomato.auth.AuthPrincipal;
import com.tomato.common.error.ApiException;
import com.tomato.eval.EvalDtos.EvalActorsRequest;
import com.tomato.eval.EvalDtos.EvalActorsResponse;
import com.tomato.eval.EvalDtos.Near;
import com.tomato.eval.EvalService;
import com.tomato.orders.OrderDtos.CreateOrderRequest;
import com.tomato.orders.OrderDtos.OrderResponse;
import com.tomato.orders.OrderService;
import com.tomato.orders.OrderService.OrderCreationResult;
import com.tomato.orders.OrderStatus;
import com.tomato.payments.PaymentWebhookService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OrderAndWebhookIntegrationTest extends IntegrationTestBase {

    private static final String WEBHOOK_SECRET = "whsec_aiopen_r2_test";

    @Autowired
    private EvalService evalService;

    @Autowired
    private OrderService orderService;

    @Autowired
    private PaymentWebhookService webhookService;

    @Test
    void idempotentOrderCreationAndStateMachine() {
        EvalActorsResponse actors = evalService.seedActors(
                new EvalActorsRequest(0, 1, 1, new Near(12.9716, 77.5946), 2));
        String restId = actors.restaurants().get(0).id();
        String custId = actors.customers().get(0).id();
        AuthPrincipal cust = new AuthPrincipal(custId, "customer");
        AuthPrincipal rest = new AuthPrincipal(restId, "restaurant");

        String key = "idem-" + UUID.randomUUID();
        CreateOrderRequest req = new CreateOrderRequest(restId, List.of(), 750, 12.97, 77.59);

        OrderCreationResult first = orderService.createOrder(cust, key, req);
        OrderCreationResult second = orderService.createOrder(cust, key, req);
        assertThat(second.body().id()).isEqualTo(first.body().id());

        CreateOrderRequest differentReq = new CreateOrderRequest(restId, List.of(), 999, 12.97, 77.59);
        assertThatThrownBy(() -> orderService.createOrder(cust, key, differentReq))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).getStatus()).isEqualTo(HttpStatus.CONFLICT));

        // Illegal transition PLACED -> READY before payment
        assertThatThrownBy(() -> orderService.transitionStatus(first.body().id(), OrderStatus.READY, rest))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).getStatus()).isEqualTo(HttpStatus.CONFLICT));
    }

    @Test
    void paymentWebhookVerifiesSignatureAndProcessesIdempotently() throws Exception {
        EvalActorsResponse actors = evalService.seedActors(
                new EvalActorsRequest(0, 1, 1, new Near(12.9716, 77.5946), 2));
        String restId = actors.restaurants().get(0).id();
        String custId = actors.customers().get(0).id();
        AuthPrincipal cust = new AuthPrincipal(custId, "customer");

        OrderResponse order = orderService.createOrder(
                cust, "idem-" + UUID.randomUUID(),
                new CreateOrderRequest(restId, List.of(), 400, 12.97, 77.59)).body();

        String eventId = "evt_" + UUID.randomUUID();
        String rawBody = """
                {"id":"%s","type":"payment.succeeded","data":{"order_id":"%s","amount":400}}
                """.formatted(eventId, order.id()).trim();

        long now = Instant.now().getEpochSecond();
        String validSig = sign(now, rawBody);

        // Forged signature rejected
        assertThatThrownBy(() -> webhookService.processWebhook("t=" + now + ",v1=deadbeef", rawBody))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).getStatus()).isEqualTo(HttpStatus.UNAUTHORIZED));

        // Stale timestamp rejected
        long stale = now - 600;
        assertThatThrownBy(() -> webhookService.processWebhook(sign(stale, rawBody), rawBody))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).getStatus()).isEqualTo(HttpStatus.UNAUTHORIZED));

        // Valid signature transitions PLACED -> ACCEPTED
        Map<String, Object> res1 = webhookService.processWebhook(validSig, rawBody);
        assertThat(res1.get("status")).isEqualTo("processed");
        assertThat(orderService.getOrder(order.id(), cust).status()).isEqualTo(OrderStatus.ACCEPTED);

        // Replayed event_id is idempotent
        Map<String, Object> res2 = webhookService.processWebhook(validSig, rawBody);
        assertThat(res2.get("status")).isEqualTo("already_processed");
    }

    private String sign(long timestamp, String rawBody) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(WEBHOOK_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] digest = mac.doFinal((timestamp + "." + rawBody).getBytes(StandardCharsets.UTF_8));
        return "t=" + timestamp + ",v1=" + HexFormat.of().formatHex(digest);
    }
}

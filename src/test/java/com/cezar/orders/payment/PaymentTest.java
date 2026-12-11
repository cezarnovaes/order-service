package com.cezar.orders.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cezar.orders.order.Order;
import com.cezar.orders.order.OrderLifecycle;
import com.cezar.orders.order.PlaceOrder;
import com.cezar.orders.payment.PaymentService.Result;
import com.cezar.orders.security.Caller;
import com.cezar.orders.support.IntegrationTest;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.transaction.support.TransactionTemplate;

class PaymentTest extends IntegrationTest {

    private static final Caller ADMIN = new Caller(0, true);

    @Autowired
    PlaceOrder placeOrder;
    @Autowired
    OrderLifecycle lifecycle;
    @Autowired
    PaymentService payments;
    @Autowired
    WebhookSignature signature;
    @Autowired
    TransactionTemplate transaction;

    private Order newOrder() {
        return placeOrder.place(newCustomer(), UUID.randomUUID().toString(),
                List.of(new PlaceOrder.Line(newProduct("100.00", 5), 1))).order();
    }

    private static PaymentEvent charge(UUID orderId, String amount) {
        String id = UUID.randomUUID().toString();
        return new PaymentEvent("evt_" + id, "ch_" + id, orderId, new BigDecimal(amount), Instant.now());
    }

    private String reasonOf(PaymentEvent event) {
        return jdbc.sql("select review_reason from payments where event_id = :id").param("id", event.eventId()).query(String.class).single();
    }

    @Test
    void the_exact_amount_pays_the_order() {
        Order order = newOrder();
        assertThat(payments.record(charge(order.getId(), "100.00"))).isEqualTo(Result.APPLIED);
        assertThat(lifecycle.get(order.getId(), ADMIN).getStatus()).hasToString("PAID");
    }

    @Test
    void a_webhook_delivered_sixteen_times_at_once_counts_once() throws Exception {
        Order order = newOrder();
        PaymentEvent event = charge(order.getId(), "100.00");

        Callable<Result> deliver = () -> payments.record(event);
        var attempts = race(Collections.nCopies(16, deliver));

        assertThat(attempts).allMatch(Attempt::succeeded);
        assertThat(attempts).extracting(Attempt::value).containsOnlyOnce(Result.APPLIED).doesNotContain(Result.REVIEW);
        assertThat(count("outbox where type = 'OrderPaid' and aggregate_id = :p", order.getId())).isEqualTo(1);
    }

    @Test
    void the_same_charge_under_a_new_event_id_is_still_a_duplicate() {
        Order order = newOrder();
        PaymentEvent event = charge(order.getId(), "100.00");
        payments.record(event);

        var again = new PaymentEvent("evt_" + UUID.randomUUID(), event.gatewayReference(), order.getId(), event.amount(), Instant.now());
        assertThat(payments.record(again)).isEqualTo(Result.DUPLICATE);
    }

    @Test
    void the_same_charge_for_another_order_or_amount_is_not_mistaken_for_a_duplicate() {
        Order order = newOrder();
        PaymentEvent event = charge(order.getId(), "100.00");
        payments.record(event);

        var otherOrder = new PaymentEvent(event.eventId(), event.gatewayReference(), newOrder().getId(), event.amount(), Instant.now());
        var otherAmount = new PaymentEvent("evt_" + UUID.randomUUID(), event.gatewayReference(), order.getId(), new BigDecimal("90.00"), Instant.now());
        var otherCharge = new PaymentEvent(event.eventId(), "ch_" + UUID.randomUUID(), order.getId(), event.amount(), Instant.now());
        for (PaymentEvent strange : List.of(otherOrder, otherAmount, otherCharge)) {
            assertThat(payments.record(strange)).isEqualTo(Result.CONFLICT);
        }
    }

    @Test
    void money_for_a_cancelled_order_is_kept_for_refund() {
        Order order = newOrder();
        lifecycle.cancel(order.getId(), ADMIN);
        PaymentEvent late = charge(order.getId(), "100.00");

        assertThat(payments.record(late)).isEqualTo(Result.REVIEW);
        assertThat(reasonOf(late)).isEqualTo("ORDER_CANCELLED");
    }

    @Test
    void a_second_charge_for_a_paid_order_is_kept_for_refund() {
        Order order = newOrder();
        payments.record(charge(order.getId(), "100.00"));
        PaymentEvent second = charge(order.getId(), "100.00");

        assertThat(payments.record(second)).isEqualTo(Result.REVIEW);
        assertThat(reasonOf(second)).isEqualTo("ALREADY_PAID");
    }

    @Test
    void a_wrong_amount_does_not_release_the_goods() {
        Order order = newOrder();
        PaymentEvent cheap = charge(order.getId(), "0.01");

        assertThat(payments.record(cheap)).isEqualTo(Result.REVIEW);
        assertThat(reasonOf(cheap)).isEqualTo("AMOUNT_MISMATCH");
        assertThat(lifecycle.get(order.getId(), ADMIN).getStatus()).hasToString("PENDING_PAYMENT");
    }

    @Test
    void money_for_an_unknown_order_waits_in_the_review_list_until_resolved() throws Exception {
        PaymentEvent orphan = charge(UUID.randomUUID(), "55.00");
        assertThat(payments.record(orphan)).isEqualTo(Result.REVIEW);

        mvc.perform(get("/api/v1/payments/review").with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].gatewayReference").value(orphan.gatewayReference()));

        long id = jdbc.sql("select id from payments where event_id = :id").param("id", orphan.eventId()).query(Long.class).single();
        long admin = newAccount("ADMIN", "unused");
        var resolve = post("/api/v1/payments/{id}/resolve", id).contentType(APPLICATION_JSON).content("{\"resolution\":\"refunded\"}")
                .with(jwt().jwt(j -> j.subject(Long.toString(admin))).authorities(new SimpleGrantedAuthority("ROLE_ADMIN")));
        mvc.perform(resolve).andExpect(status().isNoContent());
        mvc.perform(resolve).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/payments/review").with(admin()))
                .andExpect(content().string(Matchers.not(Matchers.containsString(orphan.gatewayReference()))));
    }

    @Autowired
    PaymentReview review;

    /** What the PaymentsAwaitingReview alert watches. Other tests add fresh items, so only the old one is measured. */
    @Test
    void money_left_in_the_review_list_shows_how_long_it_has_waited() {
        PaymentEvent forgotten = charge(UUID.randomUUID(), "12.00");
        payments.record(forgotten);
        jdbc.sql("update payments set received_at = now() - interval '3 days' where event_id = :id").param("id", forgotten.eventId()).update();
        payments.record(charge(UUID.randomUUID(), "13.00")); // a newer one must not hide it
        assertThat(review.oldestOpenSeconds()).isGreaterThan(Duration.ofDays(2).toSeconds());

        long id = jdbc.sql("select id from payments where event_id = :id").param("id", forgotten.eventId()).query(Long.class).single();
        review.resolve(id, newAccount("ADMIN", "unused"), "refunded");
        assertThat(review.oldestOpenSeconds()).isLessThan(Duration.ofDays(1).toSeconds());
    }

    @Test
    void the_review_list_comes_in_pages() throws Exception {
        payments.record(charge(UUID.randomUUID(), "1.00"));
        payments.record(charge(UUID.randomUUID(), "1.00"));
        long newest = jdbc.sql("select max(id) from payments where status = 'REVIEW'").query(Long.class).single();
        mvc.perform(get("/api/v1/payments/review").param("limit", "1").with(admin()))
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value(newest));
        mvc.perform(get("/api/v1/payments/review").param("limit", "1").param("before", Long.toString(newest)).with(admin()))
                .andExpect(jsonPath("$[0].id").value(Matchers.lessThan((int) newest)));
    }

    @Test
    void one_charge_cannot_pay_two_orders() {
        Order first = newOrder();
        Order second = newOrder();
        PaymentEvent event = charge(first.getId(), "100.00");
        var reused = new PaymentEvent("evt_" + UUID.randomUUID(), event.gatewayReference(), second.getId(), event.amount(), Instant.now());

        var racing = transaction.execute(status -> {
            payments.record(event);
            var other = CompletableFuture.supplyAsync(() -> payments.record(reused));
            assertThat(other).failsWithin(Duration.ofMillis(500)); // blocked on the unique key until we commit
            return other;
        });

        assertThatThrownBy(racing::join).hasRootCauseInstanceOf(IllegalStateException.class);
        assertThat(lifecycle.get(second.getId(), ADMIN).getStatus()).hasToString("PENDING_PAYMENT");
    }

    private static String json(UUID orderId) {
        String id = UUID.randomUUID().toString();
        return "{\"eventId\":\"e%s\",\"gatewayReference\":\"c%s\",\"orderId\":\"%s\",\"amount\":100.00,\"occurredAt\":\"2026-01-01T00:00:00Z\"}"
                .formatted(id, id, orderId);
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void a_signed_webhook_pays_the_order() throws Exception {
        String body = json(newOrder().getId());
        mvc.perform(post("/api/v1/webhooks/payments").contentType(APPLICATION_JSON).content(body)
                        .header("X-Signature", signature.sign(bytes(body))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result").value("APPLIED"));
    }

    @Test
    void missing_forged_tampered_or_stale_signatures_are_refused() throws Exception {
        Order order = newOrder();
        String body = json(order.getId());
        String valid = signature.sign(bytes(body));
        String tampered = body.replace("100.00", "1.00");

        mvc.perform(post("/api/v1/webhooks/payments").contentType(APPLICATION_JSON).content(body)).andExpect(status().isUnauthorized());
        for (String header : List.of("", "nonsense", "t=1,v1=" + "0".repeat(64), valid.substring(0, valid.length() - 2) + "zz")) {
            mvc.perform(post("/api/v1/webhooks/payments").contentType(APPLICATION_JSON).content(body).header("X-Signature", header))
                    .andExpect(status().isUnauthorized());
        }
        mvc.perform(post("/api/v1/webhooks/payments").contentType(APPLICATION_JSON).content(tampered).header("X-Signature", valid))
                .andExpect(status().isUnauthorized());

        clock.advance(Duration.ofMinutes(6));
        mvc.perform(post("/api/v1/webhooks/payments").contentType(APPLICATION_JSON).content(body).header("X-Signature", valid))
                .andExpect(status().isUnauthorized());
        assertThat(lifecycle.get(order.getId(), ADMIN).getStatus()).hasToString("PENDING_PAYMENT");
    }

    @Test
    void a_signed_but_broken_body_and_a_huge_body_are_refused() throws Exception {
        for (String body : List.of("{}", "null", "not json", "[]")) {
            mvc.perform(post("/api/v1/webhooks/payments").contentType(APPLICATION_JSON).content(body)
                    .header("X-Signature", signature.sign(bytes(body)))).andExpect(status().isBadRequest());
        }
        mvc.perform(post("/api/v1/webhooks/payments").contentType(APPLICATION_JSON).content(new byte[65 * 1024]))
                .andExpect(status().isContentTooLarge());
    }
}

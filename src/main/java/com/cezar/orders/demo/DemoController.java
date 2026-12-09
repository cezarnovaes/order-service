package com.cezar.orders.demo;

import com.cezar.orders.payment.PaymentEvent;
import com.cezar.orders.payment.WebhookSignature;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Profile;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/** Plays the payment gateway, so the whole flow can be tried on a laptop. Exists only in the demo profile. */
@Tag(name = "Demo gateway")
@Profile("demo")
@RestController
@RequestMapping("/api/v1/demo")
class DemoController {

    record SignedWebhook(String body, String signature) {
    }

    private final WebhookSignature signature;
    private final JsonMapper json;
    private final JdbcClient jdbc;

    DemoController(WebhookSignature signature, JsonMapper json, JdbcClient jdbc) {
        this.signature = signature;
        this.json = json;
        this.jdbc = jdbc;
    }

    @Operation(summary = "A signed webhook, ready to POST to /api/v1/webhooks/payments")
    @GetMapping("/webhook")
    SignedWebhook webhook(@RequestParam UUID orderId, @RequestParam BigDecimal amount) {
        String id = UUID.randomUUID().toString();
        String body = json.writeValueAsString(new PaymentEvent("evt_" + id, "ch_" + id, orderId, amount, Instant.now()));
        return new SignedWebhook(body, signature.sign(body.getBytes(StandardCharsets.UTF_8)));
    }

    @Operation(summary = "A settlement file for the period, with problems planted in it",
            description = "Drops the first charge, changes the second by 10.00 and adds one we never saw.")
    @GetMapping(value = "/settlement.csv", produces = MediaType.TEXT_PLAIN_VALUE)
    String settlement(@RequestParam Instant from, @RequestParam Instant to) {
        String rows = jdbc.sql("""
                        select gateway_reference || ',' || case when n = 2 then amount + 10 else amount end
                        from (select gateway_reference, amount, row_number() over (order by id) as n from payments
                              where occurred_at >= :from and occurred_at < :to) p
                        where n <> 1""")
                .param("from", Timestamp.from(from))
                .param("to", Timestamp.from(to))
                .query(String.class)
                .list().stream()
                .collect(Collectors.joining("\n"));
        return "gateway_reference,amount\n" + rows + "\nch_lost_webhook,99.90\n";
    }
}

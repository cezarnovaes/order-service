package com.cezar.orders.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cezar.orders.order.PlaceOrder.Line;
import com.cezar.orders.payment.PaymentEvent;
import com.cezar.orders.payment.PaymentService;
import com.cezar.orders.security.Caller;
import com.cezar.orders.support.IntegrationTest;
import jakarta.persistence.EntityManagerFactory;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

class OrderApiTest extends IntegrationTest {

    @Autowired
    PlaceOrder placeOrder;
    @Autowired
    OrderLifecycle lifecycle;
    @Autowired
    OrderQueries queries;
    @Autowired
    PaymentService payments;
    @Autowired
    TransactionTemplate transaction;
    @Autowired
    EntityManagerFactory entityManagers;

    private Order orderBy(long customer) {
        return placeOrder.place(customer, UUID.randomUUID().toString(), List.of(new Line(newProduct("10.00", 5), 1))).order();
    }

    @Test
    void placing_the_same_order_twice_over_http_replays_it() throws Exception {
        long customer = newCustomer();
        long product = newProduct("99.90", 5);
        String body = "{\"items\":[{\"productId\":%d,\"quantity\":2}]}".formatted(product);

        for (String replayed : List.of("false", "true")) {
            mvc.perform(post("/api/v1/orders").with(customer(customer)).header("Idempotency-Key", "checkout-1")
                            .contentType(APPLICATION_JSON).content(body))
                    .andExpect(status().isCreated())
                    .andExpect(header().string("Idempotent-Replayed", replayed))
                    .andExpect(jsonPath("$.total").value(199.80));
        }
        assertThat(stockOf(product)).isEqualTo(3);
    }

    @Test
    void out_of_stock_is_a_conflict_with_a_stable_code() throws Exception {
        long product = newProduct("1.00", 0);
        mvc.perform(post("/api/v1/orders").with(customer(newCustomer())).header("Idempotency-Key", "k")
                        .contentType(APPLICATION_JSON).content("{\"items\":[{\"productId\":%d,\"quantity\":1}]}".formatted(product)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PRODUCT_UNAVAILABLE"))
                .andExpect(jsonPath("$.productId").value(product));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{}", "{\"items\":[]}", "{\"items\":[null]}", "{\"items\":[{\"quantity\":1}]}",
            "{\"items\":[{\"productId\":1,\"quantity\":0}]}", "{\"items\":[{\"productId\":1,\"quantity\":-5}]}", "not json"
    })
    void nonsense_is_rejected(String body) throws Exception {
        mvc.perform(post("/api/v1/orders").with(customer(newCustomer())).header("Idempotency-Key", "k")
                        .contentType(APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    @Test
    void a_refusal_says_which_field_is_wrong() throws Exception {
        mvc.perform(post("/api/v1/orders").with(customer(newCustomer())).header("Idempotency-Key", "k")
                        .contentType(APPLICATION_JSON).content("{\"items\":[{\"productId\":1,\"quantity\":0}]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[0].field").value("items[0].quantity"))
                .andExpect(jsonPath("$.errors[0].message").isNotEmpty());
        mvc.perform(get("/api/v1/orders").param("limit", "0").with(customer(newCustomer())))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[0].field").value("limit"));
    }

    @Test
    void the_idempotency_key_is_mandatory() throws Exception {
        mvc.perform(post("/api/v1/orders").with(customer(newCustomer()))
                        .contentType(APPLICATION_JSON).content("{\"items\":[{\"productId\":1,\"quantity\":1}]}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void another_customers_order_looks_like_it_does_not_exist() throws Exception {
        Order order = orderBy(newCustomer());
        long stranger = newCustomer();

        mvc.perform(get("/api/v1/orders/{id}", order.getId()).with(customer(stranger))).andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/orders/{id}/cancel", order.getId()).with(customer(stranger))).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/orders").with(customer(stranger))).andExpect(jsonPath("$.items").isEmpty());
        mvc.perform(get("/api/v1/orders/{id}", order.getId()).with(admin())).andExpect(status().isOk());
    }

    @Test
    void cancelling_twice_returns_stock_once() throws Exception {
        long customer = newCustomer();
        long product = newProduct("10.00", 5);
        Order order = placeOrder.place(customer, "k", List.of(new Line(product, 2))).order();

        mvc.perform(post("/api/v1/orders/{id}/cancel", order.getId()).with(customer(customer))).andExpect(status().isOk());
        mvc.perform(post("/api/v1/orders/{id}/cancel", order.getId()).with(customer(customer)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_TRANSITION"));
        assertThat(stockOf(product)).isEqualTo(5);
    }

    @Test
    void paging_visits_every_order_once_even_while_new_ones_arrive() {
        long customer = newCustomer();
        List<UUID> placed = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            placed.addFirst(orderBy(customer).getId());
        }

        List<UUID> seen = new ArrayList<>();
        String cursor = null;
        do {
            var slice = queries.list(new Caller(customer, false), cursor, 3);
            slice.items().forEach(o -> seen.add(o.id()));
            cursor = slice.nextCursor();
            orderBy(customer); // with OFFSET this would push an already seen order onto the next page
        } while (cursor != null);

        assertThat(seen).containsExactlyElementsOf(placed);
    }

    @Test
    void only_a_paid_order_ships_and_only_once() throws Exception {
        Order order = orderBy(newCustomer());
        mvc.perform(post("/api/v1/orders/{id}/ship", order.getId()).with(admin())).andExpect(status().isConflict());

        String id = UUID.randomUUID().toString();
        payments.record(new PaymentEvent("e" + id, "c" + id, order.getId(), order.getTotal(), Instant.now()));
        mvc.perform(post("/api/v1/orders/{id}/ship", order.getId()).with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SHIPPED"));
        mvc.perform(post("/api/v1/orders/{id}/ship", order.getId()).with(admin())).andExpect(status().isConflict());
    }

    @Test
    void a_request_stuck_behind_a_lock_gives_up_and_says_try_again() {
        long product = newProduct("1.00", 5);
        long customer = newCustomer();
        transaction.executeWithoutResult(tx -> {
            jdbc.sql("select id from products where id = :id for update").param("id", product).query(Long.class).single();
            CompletableFuture.runAsync(() -> {
                try {
                    mvc.perform(post("/api/v1/orders").with(customer(customer)).header("Idempotency-Key", "k")
                                    .contentType(APPLICATION_JSON).content("{\"items\":[{\"productId\":%d,\"quantity\":1}]}".formatted(product)))
                            .andExpect(status().isServiceUnavailable())
                            .andExpect(header().string("Retry-After", "1"));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }).join();
        });
        assertThat(stockOf(product)).isEqualTo(5);
    }

    @ParameterizedTest
    @ValueSource(strings = {"garbage", "KzEwMDAwMDAwMDAtMTItMzFUMjM6NTk6NTkuOTk5OTk5OTk5WnwwMDAwMDAwMC0wMDAwLTAwMDAtMDAwMC0wMDAwMDAwMDAwMDA"})
    void a_tampered_cursor_is_a_bad_request(String cursor) throws Exception {
        mvc.perform(get("/api/v1/orders").param("cursor", cursor).with(admin()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_CURSOR"));
    }

    @Test
    void reading_an_order_with_many_items_takes_one_query() {
        long customer = newCustomer();
        List<Line> cart = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            cart.add(new Line(newProduct("1.00", 5), 1));
        }
        Order order = placeOrder.place(customer, "k", cart).order();

        var statistics = entityManagers.unwrap(SessionFactory.class).getStatistics();
        statistics.clear();
        assertThat(lifecycle.get(order.getId(), new Caller(customer, false)).getItems()).hasSize(10);
        assertThat(statistics.getPrepareStatementCount()).isEqualTo(1);
    }
}

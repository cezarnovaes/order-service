package com.cezar.orders.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cezar.orders.order.PlaceOrder.Line;
import com.cezar.orders.order.PlaceOrder.Result;
import com.cezar.orders.shared.DomainException;
import com.cezar.orders.support.IntegrationTest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class PlaceOrderTest extends IntegrationTest {

    @Autowired
    PlaceOrder placeOrder;

    private static String key() {
        return UUID.randomUUID().toString();
    }

    @Test
    void sixty_four_buyers_and_ten_units_make_exactly_ten_orders() throws Exception {
        long product = newProduct("50.00", 10);
        long customer = newCustomer();

        Callable<Result> buy = () -> placeOrder.place(customer, key(), List.of(new Line(product, 1)));
        var attempts = race(Collections.nCopies(64, buy));

        assertThat(attempts).filteredOn(Attempt::succeeded).hasSize(10);
        assertThat(attempts).filteredOn(a -> !a.succeeded())
                .allSatisfy(a -> assertThat(a.error()).isInstanceOf(DomainException.class));
        assertThat(stockOf(product)).isZero();
        assertThat(count("order_items where product_id = :p", product)).isEqualTo(10);
    }

    @Test
    void carts_listing_the_same_products_in_opposite_order_do_not_deadlock() throws Exception {
        long a = newProduct("10.00", 1000);
        long b = newProduct("10.00", 1000);
        long customer = newCustomer();

        List<Callable<Result>> buyers = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            buyers.add(() -> placeOrder.place(customer, key(), List.of(new Line(a, 1), new Line(b, 1))));
            buyers.add(() -> placeOrder.place(customer, key(), List.of(new Line(b, 1), new Line(a, 1))));
        }

        assertThat(race(buyers)).allMatch(Attempt::succeeded);
        assertThat(stockOf(a)).isEqualTo(960);
        assertThat(stockOf(b)).isEqualTo(960);
    }

    @Test
    void a_retry_storm_with_one_key_buys_once() throws Exception {
        long product = newProduct("50.00", 100);
        long customer = newCustomer();
        String key = key();

        Callable<Result> buy = () -> placeOrder.place(customer, key, List.of(new Line(product, 2)));
        var attempts = race(Collections.nCopies(32, buy));

        assertThat(attempts).allMatch(Attempt::succeeded);
        assertThat(attempts).extracting(a -> a.value().order().getId()).containsOnly(attempts.getFirst().value().order().getId());
        assertThat(attempts).filteredOn(a -> !a.value().replayed()).hasSize(1);
        assertThat(stockOf(product)).isEqualTo(98);
        assertThat(count("outbox where aggregate_id = :p", attempts.getFirst().value().order().getId())).isEqualTo(1);
    }

    @Test
    void a_customer_cannot_hold_the_stock_without_ever_paying() {
        long product = newProduct("1.00", 1000);
        long customer = newCustomer();
        for (int i = 0; i < 100; i++) { // the limit set for the tests
            placeOrder.place(customer, "k" + i, List.of(new Line(product, 1)));
        }
        assertThatThrownBy(() -> placeOrder.place(customer, "one more", List.of(new Line(product, 1))))
                .isInstanceOfSatisfying(DomainException.class, e -> assertThat(e.code()).isEqualTo("TOO_MANY_UNPAID_ORDERS"));
        assertThat(placeOrder.place(customer, "k0", List.of(new Line(product, 1))).replayed()).isTrue(); // a retry still works
        assertThat(stockOf(product)).isEqualTo(900);
    }

    @Test
    void one_key_cannot_stand_for_two_different_carts() {
        long product = newProduct("50.00", 100);
        long customer = newCustomer();
        String key = key();
        placeOrder.place(customer, key, List.of(new Line(product, 1)));

        assertThatThrownBy(() -> placeOrder.place(customer, key, List.of(new Line(product, 2))))
                .isInstanceOfSatisfying(DomainException.class, e -> assertThat(e.code()).isEqualTo("IDEMPOTENCY_KEY_REUSED"));
        assertThat(stockOf(product)).isEqualTo(99);
    }

    @Test
    void line_order_does_not_make_a_different_cart() {
        long a = newProduct("1.00", 10);
        long b = newProduct("1.00", 10);
        long customer = newCustomer();
        String key = key();
        placeOrder.place(customer, key, List.of(new Line(a, 1), new Line(b, 2)));

        assertThat(placeOrder.place(customer, key, List.of(new Line(b, 2), new Line(a, 1))).replayed()).isTrue();
    }

    @Test
    void two_customers_may_use_the_same_key() {
        long product = newProduct("1.00", 10);
        String key = key();

        var first = placeOrder.place(newCustomer(), key, List.of(new Line(product, 1)));
        var second = placeOrder.place(newCustomer(), key, List.of(new Line(product, 1)));

        assertThat(second.replayed()).isFalse();
        assertThat(second.order().getId()).isNotEqualTo(first.order().getId());
    }

    @Test
    void running_out_on_the_second_line_gives_back_the_first_and_frees_the_key() {
        long plenty = newProduct("1.00", 10);
        long none = newProduct("1.00", 0);
        long customer = newCustomer();
        String key = key();
        var cart = List.of(new Line(plenty, 3), new Line(none, 1));

        assertThatThrownBy(() -> placeOrder.place(customer, key, cart)).isInstanceOf(DomainException.class);
        assertThat(stockOf(plenty)).isEqualTo(10);

        jdbc.sql("update products set stock = 5 where id = :id").param("id", none).update();
        assertThat(placeOrder.place(customer, key, cart).replayed()).isFalse();
    }

    @Test
    void an_inactive_product_cannot_be_bought() {
        long product = newProduct("1.00", 10);
        jdbc.sql("update products set active = false where id = :id").param("id", product).update();

        assertThatThrownBy(() -> placeOrder.place(newCustomer(), key(), List.of(new Line(product, 1))))
                .isInstanceOf(DomainException.class);
    }

    @Test
    void the_same_product_on_two_lines_becomes_one() {
        long product = newProduct("10.00", 10);

        var order = placeOrder.place(newCustomer(), key(), List.of(new Line(product, 1), new Line(product, 2))).order();

        assertThat(order.getItems()).singleElement().extracting(OrderItem::getQuantity).isEqualTo(3);
        assertThat(order.getTotal()).isEqualByComparingTo("30.00");
    }
}

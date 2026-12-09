package com.cezar.orders.support;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;

import com.cezar.orders.messaging.KafkaConnection;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The whole application on a real PostgreSQL and a real Kafka, shared by every test class. Nothing is
 * cleaned between tests: each one creates the accounts and products it needs.
 */
@SpringBootTest(properties = {
        "app.scheduling.enabled=false",
        "app.order.max-unpaid=100",
        "app.jwt.secret=test-jwt-secret-with-at-least-32-characters",
        "app.payment.webhook-secret=test-webhook-secret-at-least-32-characters",
        "spring.jpa.properties.hibernate.generate_statistics=true",
        "logging.level.org.hibernate.engine.internal.StatisticalLoggingSessionEventListener=warn"
})
@AutoConfigureMockMvc
@Import({Containers.class, IntegrationTest.ClockConfig.class})
public abstract class IntegrationTest {

    @TestConfiguration(proxyBeanMethods = false)
    static class ClockConfig {

        @Bean
        @Primary
        TestClock testClock() {
            return new TestClock();
        }
    }

    @Autowired
    protected MockMvc mvc;

    @Autowired
    protected JdbcClient jdbc;

    @Autowired
    protected TestClock clock;

    @Autowired
    private KafkaConnection kafkaConnection;

    @BeforeEach
    void prepare() {
        clock.reset();
        kafkaConnection.ensure(); // what the scheduler does in production
    }

    protected long newCustomer() {
        return newAccount("CUSTOMER", "unused");
    }

    protected long newAccount(String role, String passwordHash) {
        return jdbc.sql("insert into accounts (email, password_hash, role) values (:email, :hash, :role) returning id")
                .param("email", UUID.randomUUID() + "@example.com")
                .param("hash", passwordHash)
                .param("role", role)
                .query(Long.class)
                .single();
    }

    protected long newProduct(String price, int stock) {
        String sku = "T-" + UUID.randomUUID();
        return jdbc.sql("insert into products (sku, name, price, stock) values (:sku, :sku, :price, :stock) returning id")
                .param("sku", sku)
                .param("price", new BigDecimal(price))
                .param("stock", stock)
                .query(Long.class)
                .single();
    }

    protected int stockOf(long productId) {
        return jdbc.sql("select stock from products where id = :id").param("id", productId).query(Integer.class).single();
    }

    protected int count(String from, Object param) {
        return jdbc.sql("select count(*) from " + from).param("p", param).query(Integer.class).single();
    }

    protected static RequestPostProcessor customer(long id) {
        return jwt().jwt(j -> j.subject(Long.toString(id))).authorities(new SimpleGrantedAuthority("ROLE_CUSTOMER"));
    }

    protected static RequestPostProcessor admin() {
        return jwt().jwt(j -> j.subject("0")).authorities(new SimpleGrantedAuthority("ROLE_ADMIN"));
    }

    /** Runs all the actions at the same instant and returns their results, or the exception, in order. */
    protected static <T> List<Attempt<T>> race(List<Callable<T>> actions) throws Exception {
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(actions.size())) {
            List<Future<Attempt<T>>> futures = new ArrayList<>();
            for (Callable<T> action : actions) {
                futures.add(pool.submit(() -> {
                    start.await();
                    try {
                        return new Attempt<>(action.call(), null);
                    } catch (Exception e) {
                        return new Attempt<>(null, e);
                    }
                }));
            }
            start.countDown();
            List<Attempt<T>> results = new ArrayList<>();
            for (var future : futures) {
                results.add(future.get(60, TimeUnit.SECONDS));
            }
            return results;
        }
    }

    public record Attempt<T>(T value, Exception error) {

        public boolean succeeded() {
            return error == null;
        }
    }
}

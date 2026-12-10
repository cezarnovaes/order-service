package com.cezar.orders.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cezar.orders.support.IntegrationTest;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

class ProductApiTest extends IntegrationTest {

    @Autowired
    ProductRepository products;
    @Autowired
    TransactionTemplate transaction;

    /** The classic JPA lost update: someone sells units while an admin is saving a new name. */
    @Test
    void renaming_a_product_does_not_undo_a_sale_made_meanwhile() {
        long id = newProduct("10.00", 10);

        transaction.executeWithoutResult(status -> {
            Product loaded = products.findById(id).orElseThrow();
            assertThat(loaded.getStock()).isEqualTo(10);
            CompletableFuture.runAsync(() -> jdbc.sql("update products set stock = stock - 4 where id = :id")
                    .param("id", id).update()).join();
            loaded.update("New name", new BigDecimal("12.00"), true);
        });

        assertThat(stockOf(id)).isEqualTo(6);
        assertThat(products.findById(id).orElseThrow().getName()).isEqualTo("New name");
    }

    @Test
    void admins_creating_the_same_sku_at_once_get_one_product_and_a_clear_refusal() throws Exception {
        String body = "{\"sku\":\"%s\",\"name\":\"Lamp\",\"price\":10.50,\"stock\":3}".formatted(UUID.randomUUID());
        List<Callable<String>> creates = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            creates.add(() -> {
                var response = mvc.perform(post("/api/v1/products").with(admin()).contentType(APPLICATION_JSON).content(body))
                        .andReturn().getResponse();
                return response.getStatus() == 201 ? "created" : response.getContentAsString();
            });
        }
        List<String> answers = race(creates).stream().map(Attempt::value).toList();
        assertThat(answers).filteredOn("created"::equals).hasSize(1);
        assertThat(answers).filteredOn(a -> !a.equals("created")).hasSize(7).allMatch(a -> a.contains("DUPLICATE_SKU"));
    }

    @Test
    void admin_creates_updates_and_restocks() throws Exception {
        String sku = UUID.randomUUID().toString();
        String body = "{\"sku\":\"%s\",\"name\":\"Lamp\",\"price\":10.50,\"stock\":3}".formatted(sku);

        mvc.perform(post("/api/v1/products").with(admin()).contentType(APPLICATION_JSON).content(body))
                .andExpect(status().isCreated());
        mvc.perform(post("/api/v1/products").with(admin()).contentType(APPLICATION_JSON).content(body))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DUPLICATE_SKU"));

        long id = jdbc.sql("select id from products where sku = :sku").param("sku", sku).query(Long.class).single();
        for (int repetition = 0; repetition < 2; repetition++) { // the answer got lost and the admin tried again
            mvc.perform(post("/api/v1/products/{id}/restock", id).with(admin()).header("Idempotency-Key", "delivery-1")
                            .contentType(APPLICATION_JSON).content("{\"quantity\":7}"))
                    .andExpect(jsonPath("$.stock").value(10));
        }
        mvc.perform(post("/api/v1/products/{id}/restock", id).with(admin()).header("Idempotency-Key", "delivery-1")
                        .contentType(APPLICATION_JSON).content("{\"quantity\":8}"))
                .andExpect(status().isUnprocessableContent());
        mvc.perform(post("/api/v1/products/{id}/restock", Long.MAX_VALUE).with(admin()).header("Idempotency-Key", "delivery-1")
                        .contentType(APPLICATION_JSON).content("{\"quantity\":7}"))
                .andExpect(status().isNotFound());
        mvc.perform(put("/api/v1/products/{id}", id).with(admin()).contentType(APPLICATION_JSON)
                        .content("{\"name\":\"Lamp\",\"price\":8.00,\"active\":false,\"version\":0}"))
                .andExpect(jsonPath("$.price").value(8.00))
                .andExpect(jsonPath("$.stock").value(10))
                .andExpect(jsonPath("$.version").value(1));
        mvc.perform(get("/api/v1/products/{id}", id)).andExpect(status().isNotFound()); // no longer on sale
        mvc.perform(get("/api/v1/products/{id}", id).with(admin())).andExpect(jsonPath("$.version").value(1));

        // another admin, who read the product before that change
        mvc.perform(put("/api/v1/products/{id}", id).with(admin()).contentType(APPLICATION_JSON)
                        .content("{\"name\":\"Old\",\"price\":10.50,\"active\":true,\"version\":0}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("STALE_WRITE"));
    }

    @Test
    void prices_with_fractions_of_a_cent_are_rejected() throws Exception {
        mvc.perform(post("/api/v1/products").with(admin()).contentType(APPLICATION_JSON)
                        .content("{\"sku\":\"x\",\"name\":\"x\",\"price\":1.999,\"stock\":1}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[0].field").value("price"));
    }

    @Test
    void the_catalog_is_public_and_page_size_is_capped() throws Exception {
        mvc.perform(get("/api/v1/products")).andExpect(status().isOk());
        newProduct("1.00", 1);
        mvc.perform(get("/api/v1/products").param("q", "%")).andExpect(jsonPath("$.items").isEmpty());
        mvc.perform(get("/api/v1/products").param("q", "t-")).andExpect(jsonPath("$.items").isNotEmpty());
        mvc.perform(get("/api/v1/products").param("q", "a\0b")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/products").param("page", "100000000")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/products").param("size", "100000")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/products/{id}", Long.MAX_VALUE)).andExpect(status().isNotFound());
    }
}

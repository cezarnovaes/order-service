package com.cezar.orders.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cezar.orders.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.security.crypto.password.PasswordEncoder;
import tools.jackson.databind.json.JsonMapper;

class SecurityTest extends IntegrationTest {

    @Autowired
    PasswordEncoder passwords;
    @Autowired
    JsonMapper json;

    private String emailOf(long id) {
        return jdbc.sql("select email from accounts where id = :id").param("id", id).query(String.class).single();
    }

    private static String credentials(String email, String password) {
        return "{\"email\":\"%s\",\"password\":\"%s\"}".formatted(email, password);
    }

    @Test
    void a_login_token_opens_what_its_role_allows_and_nothing_else() throws Exception {
        String email = emailOf(newAccount("CUSTOMER", passwords.encode("secret")));
        String response = mvc.perform(post("/api/v1/auth/token").contentType(APPLICATION_JSON)
                        .content(credentials(email.toUpperCase(), "secret")))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String token = "Bearer " + json.readTree(response).required("accessToken").asString();

        mvc.perform(get("/api/v1/orders").header("Authorization", token)).andExpect(status().isOk());
        mvc.perform(get("/api/v1/payments/review").header("Authorization", token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mvc.perform(get("/api/v1/orders").header("Authorization", token + "x"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().exists("WWW-Authenticate"));
    }

    @Test
    void wrong_password_and_unknown_email_are_indistinguishable() throws Exception {
        String email = emailOf(newAccount("CUSTOMER", passwords.encode("secret")));
        String wrong = mvc.perform(post("/api/v1/auth/token").contentType(APPLICATION_JSON).content(credentials(email, "nope")))
                .andExpect(status().isUnauthorized()).andReturn().getResponse().getContentAsString();
        String unknown = mvc.perform(post("/api/v1/auth/token").contentType(APPLICATION_JSON).content(credentials("ghost@example.com", "nope")))
                .andExpect(status().isUnauthorized()).andReturn().getResponse().getContentAsString();
        assertThat(wrong).isEqualTo(unknown);
    }

    @ParameterizedTest
    @CsvSource({
            "GET,  /api/v1/orders",
            "POST, /api/v1/orders",
            "POST, /api/v1/products",
            "POST, /api/v1/products/1/restock",
            "GET,  /api/v1/payments/review",
            "GET,  /api/v1/reports/sales",
            "POST, /api/v1/reconciliations",
            "GET,  /api/v1/demo/webhook",
            "GET,  /anything/else"
    })
    void strangers_get_nothing(String method, String path) throws Exception {
        mvc.perform(request(HttpMethod.valueOf(method), path)).andExpect(status().isUnauthorized());
    }

    @ParameterizedTest
    @CsvSource({
            "POST, /api/v1/products",
            "PUT,  /api/v1/products/1",
            "POST, /api/v1/products/1/restock",
            "POST, /api/v1/orders/00000000-0000-0000-0000-000000000000/ship",
            "GET,  /api/v1/payments/review",
            "GET,  /api/v1/reports/sales",
            "POST, /api/v1/reconciliations"
    })
    void customers_cannot_do_admin_work(String method, String path) throws Exception {
        mvc.perform(request(HttpMethod.valueOf(method), path).with(customer(newCustomer()))).andExpect(status().isForbidden());
    }

    @Test
    void the_demo_gateway_does_not_exist_outside_the_demo_profile() throws Exception {
        mvc.perform(get("/api/v1/demo/webhook").with(admin())).andExpect(status().isNotFound());
    }

    @Test
    void the_api_documentation_is_public() throws Exception {
        mvc.perform(get("/v3/api-docs")).andExpect(status().isOk()).andExpect(jsonPath("$.paths['/api/v1/orders'].post").exists());
    }
}

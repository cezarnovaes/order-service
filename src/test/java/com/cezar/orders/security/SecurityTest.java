package com.cezar.orders.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cezar.orders.support.IntegrationTest;
import java.sql.Connection;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.RequestBuilder;
import tools.jackson.databind.json.JsonMapper;

class SecurityTest extends IntegrationTest {

    @Autowired
    PasswordEncoder passwords;

    @Autowired
    Accounts accounts;
    @Autowired
    JsonMapper json;
    @Autowired
    JwtEncoder jwts;

    @Autowired
    DataSource database;

    /** No transaction here, and Spring reports an exhausted pool differently outside one. */
    @Test
    void without_a_free_database_connection_a_login_is_told_to_come_back() throws Exception {
        List<Connection> taken = new ArrayList<>();
        try {
            for (int i = 0; i < 20; i++) { // the size of the pool
                taken.add(database.getConnection());
            }
            mvc.perform(post("/api/v1/auth/token").contentType(APPLICATION_JSON).content(credentials("a@example.com", "x")))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(header().string("Retry-After", "1"));
        } finally {
            for (Connection connection : taken) {
                connection.close();
            }
        }
    }

    @Test
    void text_that_the_database_cannot_store_is_bad_input_and_not_a_conflict() throws Exception {
        mvc.perform(post("/api/v1/auth/token").contentType(APPLICATION_JSON).content(credentials("a\\u0000", "x")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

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
    void anyone_can_sign_up_once_and_only_as_a_customer() throws Exception {
        String email = UUID.randomUUID() + "@example.com";
        String body = "{\"email\":\"%s\",\"password\":\"long enough\",\"role\":\"ADMIN\"}".formatted(email);
        mvc.perform(post("/api/v1/accounts").contentType(APPLICATION_JSON).content(body)).andExpect(status().isCreated());
        mvc.perform(post("/api/v1/accounts").contentType(APPLICATION_JSON).content(body)).andExpect(status().isConflict());
        mvc.perform(post("/api/v1/auth/token").contentType(APPLICATION_JSON).content(credentials(email, "long enough"))).andExpect(status().isOk());
        assertThat(jdbc.sql("select role from accounts where email = :e").param("e", email).query(String.class).single()).isEqualTo("CUSTOMER");
        mvc.perform(post("/api/v1/accounts").contentType(APPLICATION_JSON).content(credentials("a@example.com", "short"))).andExpect(status().isBadRequest());
    }

    @Test
    void a_token_signed_with_our_key_but_issued_by_someone_else_is_refused() throws Exception {
        var claims = JwtClaimsSet.builder().issuer("elsewhere").subject("abc").claim("roles", List.of("ADMIN"))
                .expiresAt(Instant.now().plusSeconds(60)).build();
        String token = jwts.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
        mvc.perform(get("/api/v1/orders").header("Authorization", "Bearer " + token)).andExpect(status().isUnauthorized());
    }

    @Test
    void an_expired_token_is_refused() throws Exception {
        var claims = JwtClaimsSet.builder().issuer(SecurityConfig.ISSUER).subject("1").claim("roles", List.of("CUSTOMER"))
                .issuedAt(Instant.now().minusSeconds(7200)).expiresAt(Instant.now().minusSeconds(3600)).build();
        String token = jwts.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
        mvc.perform(get("/api/v1/orders").header("Authorization", "Bearer " + token)).andExpect(status().isUnauthorized());
    }

    @Test
    void administrators_do_not_shop() throws Exception {
        mvc.perform(post("/api/v1/orders").with(admin())).andExpect(status().isForbidden());
    }

    @Test
    void a_password_too_long_for_bcrypt_is_refused_politely() throws Exception {
        String accented = "é".repeat(40); // 40 characters, 80 bytes
        mvc.perform(post("/api/v1/accounts").contentType(APPLICATION_JSON).content(credentials("b@example.com", accented)))
                .andExpect(status().isBadRequest());
        String email = emailOf(newAccount("CUSTOMER", passwords.encode("secret")));
        mvc.perform(post("/api/v1/auth/token").contentType(APPLICATION_JSON).content(credentials(email, accented)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void a_stranger_cannot_fill_the_memory() throws Exception {
        mvc.perform(post("/api/v1/auth/token").contentType(APPLICATION_JSON).content(credentials("a@example.com", "x".repeat(70_000))))
                .andExpect(status().isContentTooLarge())
                .andExpect(jsonPath("$.code").value("PAYLOAD_TOO_LARGE"))
                .andExpect(header().exists("X-Request-Id")); // the request id filter runs first
    }

    /** A chunked body has no Content-Length, so only reading it tells how long it is. */
    @Test
    void the_limit_also_holds_for_a_body_of_unknown_length() throws Exception {
        assertThat(sendChunked(credentials("a@example.com", "x".repeat(70_000)))).isEqualTo(413);
        assertThat(sendChunked(credentials("a@example.com", "wrong"))).isEqualTo(401);
    }

    private int sendChunked(String body) throws Exception {
        RequestBuilder chunked = context -> new MockHttpServletRequest(context, "POST", "/api/v1/auth/token") {
            {
                setContentType("application/json");
                setContent(body.getBytes());
            }

            @Override
            public long getContentLengthLong() {
                return -1;
            }
        };
        return mvc.perform(chunked).andReturn().getResponse().getStatus();
    }

    @Test
    void the_demo_page_does_not_exist_outside_the_demo_profile() throws Exception {
        mvc.perform(get("/index.html")).andExpect(status().isUnauthorized());
        mvc.perform(get("/assets/lab.js")).andExpect(status().isUnauthorized());
    }

    @Test
    void a_first_administrator_that_cannot_work_stops_the_application() {
        assertThatThrownBy(() -> new FirstAdmin("new@example.com", "short", accounts, passwords).run(null))
                .isInstanceOf(IllegalStateException.class);
        String customer = emailOf(newCustomer());
        assertThatThrownBy(() -> new FirstAdmin(customer, "long enough password", accounts, passwords).run(null))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void the_first_administrator_is_created_once_and_follows_a_rotated_password() {
        String email = UUID.randomUUID() + "@example.com";
        new FirstAdmin(email, "first password", accounts, passwords).run(null);
        new FirstAdmin(email, "first password", accounts, passwords).run(null);
        assertThat(count("accounts where email = :p", email)).isEqualTo(1);

        new FirstAdmin(email, "rotated password", accounts, passwords).run(null); // secrets_version was raised
        String hash = jdbc.sql("select password_hash from accounts where email = :e and role = 'ADMIN'").param("e", email).query(String.class).single();
        assertThat(passwords.matches("rotated password", hash)).isTrue();
        assertThat(passwords.matches("first password", hash)).isFalse();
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
            "POST, /api/v1/payments/1/resolve",
            "GET,  /api/v1/reports/sales",
            "POST, /api/v1/reconciliations",
            "GET,  /api/v1/demo/webhook"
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

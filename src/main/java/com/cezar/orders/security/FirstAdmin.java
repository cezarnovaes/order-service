package com.cezar.orders.security;

import java.util.Locale;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/** Signing up only makes customers, so the first administrator comes from the configuration. */
@Component
@ConditionalOnProperty("admin.email")
class FirstAdmin implements ApplicationRunner {

    private final String email;
    private final String password;
    private final JdbcClient jdbc;
    private final PasswordEncoder passwords;

    FirstAdmin(@Value("${admin.email}") String email, @Value("${admin.password}") String password,
               JdbcClient jdbc, PasswordEncoder passwords) {
        this.email = email;
        this.password = password;
        this.jdbc = jdbc;
        this.passwords = passwords;
    }

    /** Does nothing if the administrator exists already. Anything else wrong stops the application, not just this. */
    @Override
    public void run(ApplicationArguments args) {
        if (password.length() < 12) {
            throw new IllegalStateException("ADMIN_PASSWORD needs at least 12 characters");
        }
        jdbc.sql("""
                        insert into accounts (email, password_hash, role) values (:email, :hash, 'ADMIN')
                        on conflict do nothing""")
                .param("email", email.toLowerCase(Locale.ROOT))
                .param("hash", passwords.encode(password))
                .update();
        String role = jdbc.sql("select role from accounts where email = :email")
                .param("email", email.toLowerCase(Locale.ROOT))
                .query(String.class)
                .single();
        if (!role.equals("ADMIN")) {
            throw new IllegalStateException("ADMIN_EMAIL belongs to a customer; choose another one");
        }
    }
}

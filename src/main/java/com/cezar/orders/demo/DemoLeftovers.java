package com.cezar.orders.demo;

import java.util.List;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * Turning the demo off does not empty the database it filled, and its logins have a password printed in the README,
 * one of them an administrator's. Outside the demo the application refuses to start while any of them still works.
 */
@Component
@Profile("!demo")
class DemoLeftovers implements ApplicationRunner {

    private final JdbcClient jdbc;
    private final PasswordEncoder passwords;

    DemoLeftovers(JdbcClient jdbc, PasswordEncoder passwords) {
        this.jdbc = jdbc;
        this.passwords = passwords;
    }

    @Override
    public void run(ApplicationArguments args) {
        List<String> open = jdbc.sql("select email, password_hash from accounts where email in (:logins)")
                .param("logins", DemoData.LOGINS)
                .query((rs, n) -> passwords.matches(DemoData.PASSWORD, rs.getString("password_hash")) ? rs.getString("email") : null)
                .list().stream().filter(email -> email != null).toList();
        if (!open.isEmpty()) {
            throw new IllegalStateException("This database still has the demo's public logins " + open
                    + ". Start from an empty one (docker compose down -v), or delete those accounts.");
        }
    }
}

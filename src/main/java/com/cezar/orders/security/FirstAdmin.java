package com.cezar.orders.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/** Signing up only makes customers, so the first administrator comes from the configuration. */
@Component
@ConditionalOnProperty("admin.email")
class FirstAdmin implements ApplicationRunner {

    private final String email;
    private final String password;
    private final Accounts accounts;
    private final PasswordEncoder passwords;

    FirstAdmin(@Value("${admin.email}") String email, @Value("${admin.password}") String password,
               Accounts accounts, PasswordEncoder passwords) {
        this.email = email;
        this.password = password;
        this.accounts = accounts;
        this.passwords = passwords;
    }

    /**
     * Creates the administrator once. After that ADMIN_PASSWORD stays the source of truth: when it is rotated, the next
     * start applies it (tokens issued before keep working until they expire). Anything wrong stops the application.
     */
    @Override
    public void run(ApplicationArguments args) {
        if (password.length() < 12) {
            throw new IllegalStateException("ADMIN_PASSWORD needs at least 12 characters");
        }
        accounts.create(email, passwords.encode(password), "ADMIN");
        Accounts.Account admin = accounts.byEmail(email).orElseThrow();
        if (!admin.role().equals("ADMIN")) {
            throw new IllegalStateException("ADMIN_EMAIL belongs to a customer; choose another one");
        }
        if (!passwords.matches(password, admin.passwordHash())) {
            accounts.changeAdminPassword(email, passwords.encode(password));
        }
    }
}

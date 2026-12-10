package com.cezar.orders.security;

import java.util.Locale;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** The accounts table. E-mails are stored in lower case, so every lookup goes through here. */
@Repository
class Accounts {

    record Account(long id, String passwordHash, String role) {
    }

    private final JdbcClient jdbc;

    Accounts(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Optional<Account> byEmail(String email) {
        return jdbc.sql("select id, password_hash, role from accounts where email = :email")
                .param("email", normalized(email))
                .query(Account.class)
                .optional();
    }

    /**
     * One statement, so two sign-ups with the same e-mail cannot both pass a check first.
     *
     * @return false if the e-mail is taken
     */
    boolean create(String email, String passwordHash, String role) {
        return jdbc.sql("""
                        insert into accounts (email, password_hash, role) values (:email, :hash, :role)
                        on conflict do nothing""")
                .param("email", normalized(email))
                .param("hash", passwordHash)
                .param("role", role)
                .update() == 1;
    }

    /** Only ever an administrator's: customers choose their own passwords. */
    void changeAdminPassword(String email, String passwordHash) {
        jdbc.sql("update accounts set password_hash = :hash where email = :email and role = 'ADMIN'")
                .param("email", normalized(email))
                .param("hash", passwordHash)
                .update();
    }

    private static String normalized(String email) {
        return email.toLowerCase(Locale.ROOT);
    }
}

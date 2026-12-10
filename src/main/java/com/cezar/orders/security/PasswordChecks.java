package com.cezar.orders.security;

import com.cezar.orders.shared.DomainException;
import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * BCrypt is slow on purpose, and sign-in and sign-up run it without authentication: a flood of them would take every core
 * and the whole shop with it. So at most half the cores hash passwords at once, and a request that waits too long for
 * its turn gets a 503. Per-address limits belong in front, where the addresses are known (the WAF in infra/).
 */
@Component
class PasswordChecks {

    private final PasswordEncoder encoder;
    private final Semaphore slots;
    private final Duration wait;

    @Autowired
    PasswordChecks(PasswordEncoder encoder) {
        this(encoder, Math.max(1, Runtime.getRuntime().availableProcessors() / 2), Duration.ofSeconds(2));
    }

    PasswordChecks(PasswordEncoder encoder, int slots, Duration wait) {
        this.encoder = encoder;
        this.slots = new Semaphore(slots);
        this.wait = wait;
    }

    boolean matches(String password, String hash) {
        return inTurn(() -> encoder.matches(password, hash));
    }

    String encode(String password) {
        return inTurn(() -> encoder.encode(password));
    }

    private <T> T inTurn(Supplier<T> work) {
        try {
            if (!slots.tryAcquire(wait.toMillis(), TimeUnit.MILLISECONDS)) {
                throw busy();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw busy();
        }
        try {
            return work.get();
        } finally {
            slots.release();
        }
    }

    private static DomainException busy() {
        return new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "BUSY", "Too many sign-ins at once; retry shortly");
    }
}

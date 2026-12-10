package com.cezar.orders.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cezar.orders.shared.DomainException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;

class PasswordChecksTest {

    /** A hash that takes as long as the test says, standing in for BCrypt under a flood. */
    private static final class SlowEncoder implements PasswordEncoder {
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        @Override
        public String encode(CharSequence raw) {
            return "hash";
        }

        @Override
        public boolean matches(CharSequence raw, String hash) {
            started.countDown();
            try {
                return release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    @Test
    void a_check_beyond_the_limit_is_refused_instead_of_taking_another_core() throws Exception {
        var encoder = new SlowEncoder();
        var checks = new PasswordChecks(encoder, 1, Duration.ofMillis(200));
        var first = CompletableFuture.supplyAsync(() -> checks.matches("secret", "hash"));
        assertThat(encoder.started.await(5, TimeUnit.SECONDS)).isTrue();

        assertThatThrownBy(() -> checks.encode("other"))
                .isInstanceOfSatisfying(DomainException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));

        encoder.release.countDown();
        assertThat(first.get(5, TimeUnit.SECONDS)).isTrue();
        assertThat(checks.encode("other")).isEqualTo("hash"); // the slot was given back
    }
}

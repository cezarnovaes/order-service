package com.cezar.orders.demo;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cezar.orders.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.crypto.password.PasswordEncoder;

class DemoLeftoversTest extends IntegrationTest {

    @Autowired
    PasswordEncoder passwords;

    /** Someone ran the demo, then turned it off for real use on the same database. */
    @Test
    void the_application_refuses_to_start_while_a_public_demo_login_still_works() {
        var guard = new DemoLeftovers(jdbc, passwords);
        assertThatCode(() -> guard.run(null)).doesNotThrowAnyException();

        jdbc.sql("insert into accounts (email, password_hash, role) values ('bruno@example.com', :hash, 'CUSTOMER')")
                .param("hash", passwords.encode(DemoData.PASSWORD)).update();
        try {
            assertThatThrownBy(() -> guard.run(null)).hasMessageContaining("bruno@example.com").hasMessageContaining("down -v");

            jdbc.sql("update accounts set password_hash = :hash where email = 'bruno@example.com'")
                    .param("hash", passwords.encode("a password nobody published")).update();
            assertThatCode(() -> guard.run(null)).doesNotThrowAnyException(); // changed, so no longer public
        } finally {
            jdbc.sql("delete from accounts where email = 'bruno@example.com'").update();
        }
    }
}

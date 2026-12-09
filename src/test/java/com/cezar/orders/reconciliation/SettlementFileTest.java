package com.cezar.orders.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cezar.orders.shared.DomainException;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SettlementFileTest {

    private static byte[] file(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void reads_windows_line_endings_and_skips_blank_lines() {
        assertThat(SettlementFile.parse(file("gateway_reference,amount\r\nch_1,10.50\r\n\r\nch_2,3\r\n")))
                .extracting(SettlementFile.Line::gatewayReference).containsExactly("ch_1", "ch_2");
    }

    @ParameterizedTest
    @ValueSource(strings = {"ch_1", "ch_1,", ",10", "ch_1,abc", "ch_1,-5.00", "ch_1,1e9", "ch_1,1.999", "ch_1,10,extra", "ok,1\nok,2"})
    void refuses_a_bad_line_and_says_which(String rows) {
        assertThatThrownBy(() -> SettlementFile.parse(file("gateway_reference,amount\n" + rows)))
                .isInstanceOf(DomainException.class)
                .hasMessageStartingWith("Line ");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "ch_1,10.00", "amount,gateway_reference"})
    void refuses_a_missing_header(String text) {
        assertThatThrownBy(() -> SettlementFile.parse(file(text))).hasMessageContaining("header");
    }
}

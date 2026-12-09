package com.cezar.orders.reconciliation;

import com.cezar.orders.shared.DomainException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;

/** The gateway's settlement file: header {@code gateway_reference,amount}, then one charge per line. */
final class SettlementFile {

    private static final String HEADER = "gateway_reference,amount";
    /** Plain decimals only: BigDecimal alone would also accept things like 1E+9. */
    private static final Pattern AMOUNT = Pattern.compile("\\d{1,12}(\\.\\d{1,2})?");

    record Line(String gatewayReference, BigDecimal amount) {
    }

    private SettlementFile() {
    }

    static List<Line> parse(byte[] content) {
        List<String> rows = new String(content, StandardCharsets.UTF_8).replaceFirst("^\uFEFF", "").lines().toList();
        if (rows.isEmpty() || !rows.getFirst().strip().equals(HEADER)) {
            throw invalid(1, "expected the header " + HEADER);
        }
        List<Line> lines = new ArrayList<>(rows.size());
        Set<String> seen = new HashSet<>();
        for (int i = 1; i < rows.size(); i++) {
            if (rows.get(i).isBlank()) {
                continue;
            }
            Line line = parseLine(rows.get(i), i + 1);
            if (!seen.add(line.gatewayReference())) {
                throw invalid(i + 1, "reference appears twice");
            }
            lines.add(line);
        }
        return lines;
    }

    private static Line parseLine(String row, int number) {
        String[] columns = row.split(",", -1);
        if (columns.length != 2 || columns[0].isBlank() || columns[0].length() > 100) {
            throw invalid(number, "expected a reference and an amount");
        }
        String amount = columns[1].strip();
        if (!AMOUNT.matcher(amount).matches()) {
            throw invalid(number, "amount is not valid");
        }
        return new Line(columns[0].strip(), new BigDecimal(amount));
    }

    private static DomainException invalid(int line, String reason) {
        return new DomainException(HttpStatus.UNPROCESSABLE_CONTENT, "INVALID_FILE",
                "Line " + line + ": " + reason, Map.of("line", line));
    }
}

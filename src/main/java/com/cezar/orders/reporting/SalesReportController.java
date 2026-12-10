package com.cezar.orders.reporting;

import com.cezar.orders.shared.DomainException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.time.LocalDate;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "Reports")
@RestController
@RequestMapping("/api/v1/reports")
class SalesReportController {

    private final SalesReport report;

    SalesReportController(SalesReport report) {
        this.report = report;
    }

    @Operation(summary = "Paid sales per UTC day and the ten best sellers (admin)",
            description = "Read from a projection fed by Kafka, so it lags the orders by about a second.")
    @GetMapping("/sales")
    SalesReport.Report sales(@RequestParam LocalDate from, @RequestParam LocalDate to) {
        if (from.getYear() < 2000 || to.getYear() > 2100 || from.isAfter(to) || from.plusYears(1).isBefore(to)) {
            throw new DomainException(HttpStatus.BAD_REQUEST, "INVALID_PERIOD", "'from' must not be after 'to', one year at most");
        }
        return report.between(from, to);
    }
}

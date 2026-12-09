package com.cezar.orders.reporting;

import com.cezar.orders.shared.DomainException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "Reports")
@RestController
@RequestMapping("/api/v1/reports")
class SalesReportController {

    record DaySales(LocalDate day, long units, BigDecimal revenue) {
    }

    record ProductSales(long productId, String sku, String name, long units, BigDecimal revenue) {
    }

    record Report(LocalDate from, LocalDate to, BigDecimal revenue, List<DaySales> days, List<ProductSales> topProducts) {
    }

    private final JdbcClient jdbc;

    SalesReportController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Operation(summary = "Paid sales per UTC day and the ten best sellers (admin)",
            description = "Read from a projection fed by Kafka, so it lags the orders by about a second.")
    @GetMapping("/sales")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ) // both queries see the same moment
    Report sales(@RequestParam LocalDate from, @RequestParam LocalDate to) {
        if (from.getYear() < 2000 || to.getYear() > 2100 || from.isAfter(to) || from.plusYears(1).isBefore(to)) {
            throw new DomainException(HttpStatus.BAD_REQUEST, "INVALID_PERIOD", "'from' must not be after 'to', one year at most");
        }
        List<DaySales> days = jdbc.sql("""
                        select day, sum(units) as units, sum(revenue) as revenue from daily_product_sales
                        where day between :from and :to group by day order by day""")
                .param("from", from)
                .param("to", to)
                .query(DaySales.class)
                .list();
        List<ProductSales> top = jdbc.sql("""
                        select s.product_id, p.sku, p.name, sum(s.units) as units, sum(s.revenue) as revenue
                        from daily_product_sales s join products p on p.id = s.product_id
                        where s.day between :from and :to
                        group by s.product_id, p.sku, p.name order by revenue desc, s.product_id limit 10""")
                .param("from", from)
                .param("to", to)
                .query(ProductSales.class)
                .list();
        BigDecimal revenue = days.stream().map(DaySales::revenue).reduce(BigDecimal.ZERO, BigDecimal::add);
        return new Report(from, to, revenue, days, top);
    }
}

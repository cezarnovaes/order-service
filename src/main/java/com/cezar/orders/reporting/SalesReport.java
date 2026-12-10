package com.cezar.orders.reporting;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Reads the projection that {@link SalesProjection} keeps up to date. It never touches the orders tables. */
@Repository
class SalesReport {

    record DaySales(LocalDate day, long units, BigDecimal revenue) {
    }

    record ProductSales(long productId, String sku, String name, long units, BigDecimal revenue) {
    }

    record Report(LocalDate from, LocalDate to, BigDecimal revenue, List<DaySales> days, List<ProductSales> topProducts) {
    }

    private final JdbcClient jdbc;

    SalesReport(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** REPEATABLE READ, so that both queries see the same moment and the total matches the best sellers. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Report between(LocalDate from, LocalDate to) {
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

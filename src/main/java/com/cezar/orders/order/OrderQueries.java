package com.cezar.orders.order;

import com.cezar.orders.security.Caller;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * The order list, one query per page. Keyset instead of OFFSET: page 10,000 costs the same as page 1,
 * and an order placed while someone pages does not shift or repeat rows.
 */
@Service
class OrderQueries {

    record Summary(UUID id, long customerId, OrderStatus status, BigDecimal total, Instant createdAt) {
    }

    record Slice(List<Summary> items, String nextCursor) {
    }

    private final JdbcClient jdbc;

    OrderQueries(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Slice list(Caller caller, String cursor, int limit) {
        List<String> conditions = new ArrayList<>();
        Map<String, Object> params = new HashMap<>();
        params.put("limit", limit + 1); // one extra row tells whether there is a next page
        if (!caller.admin()) {
            conditions.add("customer_id = :customerId");
            params.put("customerId", caller.accountId());
        }
        if (cursor != null) {
            OrderCursor after = OrderCursor.decode(cursor);
            conditions.add("(created_at, id) < (:createdAt, :id)");
            params.put("createdAt", Timestamp.from(after.createdAt()));
            params.put("id", after.id());
        }
        String where = conditions.isEmpty() ? "" : "where " + String.join(" and ", conditions);
        List<Summary> rows = jdbc.sql("""
                        select id, customer_id, status, total, created_at from orders
                        %s order by created_at desc, id desc limit :limit""".formatted(where))
                .params(params)
                .query((rs, n) -> new Summary(rs.getObject("id", UUID.class), rs.getLong("customer_id"),
                        OrderStatus.valueOf(rs.getString("status")), rs.getBigDecimal("total"),
                        rs.getTimestamp("created_at").toInstant()))
                .list();
        if (rows.size() <= limit) {
            return new Slice(rows, null);
        }
        List<Summary> page = rows.subList(0, limit);
        Summary last = page.getLast();
        return new Slice(page, new OrderCursor(last.createdAt(), last.id()).encode());
    }
}

package com.cezar.orders.catalog;

import com.cezar.orders.shared.DomainException;
import java.math.BigDecimal;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The only writer of {@code products.stock}.
 *
 * <p>The check and the decrement are one statement, so the row lock PostgreSQL takes for the UPDATE also
 * protects the check: two buyers of the last unit cannot both pass it. Callers that touch several
 * products must do so in ascending id order, otherwise two transactions could deadlock.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
public class StockService {

    /** What was reserved, with the price read by the very statement that reserved it. */
    public record Reservation(long productId, String sku, String name, BigDecimal price) {
    }

    private final JdbcClient jdbc;

    StockService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Reservation reserve(long productId, int quantity) {
        requirePositive(quantity);
        return jdbc.sql("""
                        update products set stock = stock - :quantity
                        where id = :id and active and stock >= :quantity
                        returning id as product_id, sku, name, price""")
                .param("id", productId)
                .param("quantity", quantity)
                .query(Reservation.class)
                .optional()
                .orElseThrow(() -> new DomainException(HttpStatus.CONFLICT, "PRODUCT_UNAVAILABLE",
                        "Product " + productId + " is not on sale or does not have enough stock",
                        Map.of("productId", productId)));
    }

    public void release(long productId, int quantity) {
        requirePositive(quantity);
        jdbc.sql("update products set stock = stock + :quantity where id = :id")
                .param("id", productId)
                .param("quantity", quantity)
                .update();
    }

    /** Reserving a negative quantity would add stock, and releasing one would take it. */
    private static void requirePositive(int quantity) {
        if (quantity <= 0) {
            throw new IllegalArgumentException("Quantity must be positive");
        }
    }
}

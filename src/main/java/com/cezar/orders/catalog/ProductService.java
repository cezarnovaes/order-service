package com.cezar.orders.catalog;

import com.cezar.orders.shared.DomainException;
import java.math.BigDecimal;
import java.sql.SQLException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly = true)
class ProductService {

    private final ProductRepository products;
    private final StockService stock;
    private final JdbcClient jdbc;

    ProductService(ProductRepository products, StockService stock, JdbcClient jdbc) {
        this.products = products;
        this.stock = stock;
        this.jdbc = jdbc;
    }

    Page<Product> onSale(String text, Pageable pageable) {
        return products.findByActiveTrueAndNameContainingIgnoreCase(text, pageable);
    }

    Product onSale(long id) {
        return products.findById(id).filter(Product::isActive).orElseThrow(() -> DomainException.notFound("Product"));
    }

    Product get(long id) {
        return products.findById(id).orElseThrow(() -> DomainException.notFound("Product"));
    }

    /**
     * The unique constraint decides, not a check beforehand: two admins creating the same SKU at the same moment would
     * both pass a check, and the loser would get a vague error instead of this one.
     */
    @Transactional
    Product create(Product product) {
        try {
            return products.saveAndFlush(product);
        } catch (DataIntegrityViolationException e) {
            if (e.getMostSpecificCause() instanceof SQLException sql && "23505".equals(sql.getSQLState())
                    && String.valueOf(sql.getMessage()).contains("products_sku_key")) {
                throw new DomainException(HttpStatus.CONFLICT, "DUPLICATE_SKU", "SKU already in use");
            }
            throw e;
        }
    }

    @Transactional
    Product update(long id, int version, String name, BigDecimal price, boolean active) {
        Product product = get(id);
        if (product.getVersion() != version) {
            throw new ObjectOptimisticLockingFailureException(Product.class, id);
        }
        product.update(name, price, active);
        return products.saveAndFlush(product); // so the response carries the new version
    }

    /** A repeated request must not add the units again: the shop would sell goods it does not have. */
    @Transactional
    Product restock(long id, String idempotencyKey, int quantity) {
        if (!products.existsById(id)) {
            throw DomainException.notFound("Product");
        }
        int inserted = jdbc.sql("""
                        insert into restocks (product_id, idempotency_key, quantity) values (:id, :key, :quantity)
                        on conflict do nothing""")
                .param("id", id)
                .param("key", idempotencyKey)
                .param("quantity", quantity)
                .update();
        if (inserted == 1) {
            stock.release(id, quantity); // before the read, so the entity is loaded with the new amount
        } else if (quantityOfRestock(id, idempotencyKey) != quantity) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_CONTENT, "IDEMPOTENCY_KEY_REUSED",
                    "This Idempotency-Key was already used for a different quantity");
        }
        return get(id);
    }

    private int quantityOfRestock(long id, String idempotencyKey) {
        return jdbc.sql("select quantity from restocks where product_id = :id and idempotency_key = :key")
                .param("id", id)
                .param("key", idempotencyKey)
                .query(Integer.class)
                .single();
    }
}

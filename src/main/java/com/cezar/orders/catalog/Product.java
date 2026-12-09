package com.cezar.orders.catalog;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.math.BigDecimal;

@Entity
@Table(name = "products")
class Product {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, updatable = false)
    private String sku;

    @Column(nullable = false)
    private String name;

    @Column(nullable = false)
    private BigDecimal price;

    /**
     * Not updatable through JPA. An entity update writes every column, so renaming a product would also
     * write back the stock read moments earlier and silently undo any sale in between.
     * Stock only moves through {@link StockService}.
     */
    @Column(nullable = false, updatable = false)
    private int stock;

    @Column(nullable = false)
    private boolean active = true;

    @Version
    private int version;

    protected Product() {
    }

    Product(String sku, String name, BigDecimal price, int stock) {
        this.sku = sku;
        this.name = name;
        this.price = price;
        this.stock = stock;
    }

    void update(String name, BigDecimal price, boolean active) {
        this.name = name;
        this.price = price;
        this.active = active;
    }

    Long getId() {
        return id;
    }

    String getSku() {
        return sku;
    }

    String getName() {
        return name;
    }

    BigDecimal getPrice() {
        return price;
    }

    int getVersion() {
        return version;
    }

    int getStock() {
        return stock;
    }

    boolean isActive() {
        return active;
    }
}

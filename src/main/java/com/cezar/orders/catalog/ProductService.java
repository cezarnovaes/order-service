package com.cezar.orders.catalog;

import com.cezar.orders.shared.DomainException;
import java.math.BigDecimal;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly = true)
class ProductService {

    private final ProductRepository products;
    private final StockService stock;

    ProductService(ProductRepository products, StockService stock) {
        this.products = products;
        this.stock = stock;
    }

    Page<Product> onSale(String text, Pageable pageable) {
        return products.findByActiveTrueAndNameContainingIgnoreCase(text, pageable);
    }

    Product onSale(long id) {
        return products.findById(id).filter(Product::isActive).orElseThrow(() -> DomainException.notFound("Product"));
    }

    private Product get(long id) {
        return products.findById(id).orElseThrow(() -> DomainException.notFound("Product"));
    }

    @Transactional
    Product create(Product product) {
        if (products.existsBySku(product.getSku())) {
            throw new DomainException(HttpStatus.CONFLICT, "DUPLICATE_SKU", "SKU already in use");
        }
        return products.save(product);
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

    @Transactional
    Product restock(long id, int quantity) {
        stock.release(id, quantity); // before the read, so the entity is loaded with the new amount
        return get(id);
    }
}

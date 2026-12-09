package com.cezar.orders.catalog;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

interface ProductRepository extends JpaRepository<Product, Long> {

    /** Served by the trigram index products_name_idx, which is why it can match the middle of a word. */
    Page<Product> findByActiveTrueAndNameContainingIgnoreCase(String text, Pageable pageable);

    boolean existsBySku(String sku);
}

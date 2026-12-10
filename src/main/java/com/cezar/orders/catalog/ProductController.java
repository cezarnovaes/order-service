package com.cezar.orders.catalog;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.net.URI;
import java.util.List;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "Products")
@RestController
@RequestMapping("/api/v1/products")
class ProductController {

    private final ProductService service;

    ProductController(ProductService service) {
        this.service = service;
    }

    record ProductView(long id, String sku, String name, BigDecimal price, int stock, boolean active, int version) {

        static ProductView of(Product p) {
            return new ProductView(p.getId(), p.getSku(), p.getName(), p.getPrice(), p.getStock(), p.isActive(), p.getVersion());
        }
    }

    record ProductPage(List<ProductView> items, int page, int totalPages, long totalItems) {
    }

    record NewProduct(
            @NotBlank @Size(max = 64) String sku,
            @NotBlank @Size(max = 200) String name,
            @NotNull @Positive @Digits(integer = 6, fraction = 2) BigDecimal price,
            @PositiveOrZero @Max(1_000_000) int stock) {
    }

    record ProductChange(
            @NotBlank @Size(max = 200) String name,
            @NotNull @Positive @Digits(integer = 6, fraction = 2) BigDecimal price,
            @NotNull Boolean active,
            @NotNull Integer version) {
    }

    record Restock(@Min(1) @Max(1_000_000) int quantity) {
    }

    @Operation(summary = "Search the products on sale")
    @GetMapping
    ProductPage list(@RequestParam(defaultValue = "") @Size(max = 100) @Pattern(regexp = "\\P{Cntrl}*") String q,
                     @RequestParam(defaultValue = "0") @Min(0) @Max(10_000) int page,
                     @RequestParam(defaultValue = "24") @Min(1) @Max(100) int size) {
        Page<Product> found = service.onSale(q, PageRequest.of(page, size, Sort.by("sku")));
        return new ProductPage(found.map(ProductView::of).getContent(), page, found.getTotalPages(), found.getTotalElements());
    }

    @Operation(summary = "Read one product", description = "Only administrators see a product that is no longer on sale.")
    @GetMapping("/{id}")
    ProductView get(@PathVariable long id, HttpServletRequest request) {
        return ProductView.of(request.isUserInRole("ADMIN") ? service.get(id) : service.onSale(id));
    }

    @Operation(summary = "Add a product (admin)")
    @PostMapping
    ResponseEntity<ProductView> create(@Valid @RequestBody NewProduct body) {
        Product product = service.create(new Product(body.sku(), body.name(), body.price(), body.stock()));
        return ResponseEntity.created(URI.create("/api/v1/products/" + product.getId())).body(ProductView.of(product));
    }

    @Operation(summary = "Change name, price or availability (admin)",
            description = "Never touches stock, so it cannot undo a sale happening at the same time. Send the version you read: "
                    + "if someone else changed the product since, the answer is 409 instead of overwriting their change.")
    @PutMapping("/{id}")
    ProductView update(@PathVariable long id, @Valid @RequestBody ProductChange body) {
        return ProductView.of(service.update(id, body.version(), body.name(), body.price(), body.active()));
    }

    @Operation(summary = "Add units to stock (admin)", description = "Repeating a request with the same Idempotency-Key adds them once.")
    @PostMapping("/{id}/restock")
    ProductView restock(@PathVariable long id, @RequestHeader("Idempotency-Key") @NotBlank @Size(max = 100) String idempotencyKey,
                        @Valid @RequestBody Restock body) {
        return ProductView.of(service.restock(id, idempotencyKey, body.quantity()));
    }
}

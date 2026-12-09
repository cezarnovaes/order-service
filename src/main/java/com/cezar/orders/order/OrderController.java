package com.cezar.orders.order;

import com.cezar.orders.security.Caller;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "Orders")
@RestController
@RequestMapping("/api/v1/orders")
class OrderController {

    private final PlaceOrder placeOrder;
    private final OrderLifecycle lifecycle;
    private final OrderQueries queries;

    OrderController(PlaceOrder placeOrder, OrderLifecycle lifecycle, OrderQueries queries) {
        this.placeOrder = placeOrder;
        this.lifecycle = lifecycle;
        this.queries = queries;
    }

    record NewOrder(@NotEmpty @Size(max = 50) List<@Valid @NotNull NewLine> items) {
    }

    record NewLine(@NotNull Long productId, @Min(1) @Max(1000) int quantity) {
    }

    record OrderView(UUID id, OrderStatus status, BigDecimal total, Instant createdAt, Instant expiresAt, Instant paidAt,
                     List<ItemView> items) {

        static OrderView of(Order o) {
            return new OrderView(o.getId(), o.getStatus(), o.getTotal(), o.getCreatedAt(), o.getExpiresAt(), o.getPaidAt(),
                    o.getItems().stream()
                            .map(i -> new ItemView(i.getProductId(), i.getSku(), i.getName(), i.getUnitPrice(), i.getQuantity()))
                            .toList());
        }
    }

    record ItemView(long productId, String sku, String name, BigDecimal unitPrice, int quantity) {
    }

    @Operation(summary = "Place an order (customer)",
            description = "Repeating a request with the same Idempotency-Key returns the original order, "
                    + "flagged by the Idempotent-Replayed header, instead of buying twice.")
    @PostMapping
    ResponseEntity<OrderView> place(@RequestHeader("Idempotency-Key") @NotBlank @Size(max = 100) String idempotencyKey,
                                    @Valid @RequestBody NewOrder body, Authentication authentication) {
        List<PlaceOrder.Line> lines = body.items().stream()
                .map(i -> new PlaceOrder.Line(i.productId(), i.quantity()))
                .toList();
        var result = placeOrder.place(Caller.of(authentication).accountId(), idempotencyKey, lines);
        return ResponseEntity.created(URI.create("/api/v1/orders/" + result.order().getId()))
                .header("Idempotent-Replayed", Boolean.toString(result.replayed()))
                .body(OrderView.of(result.order()));
    }

    @Operation(summary = "List orders, newest first", description = "Customers see their own orders, admins see all.")
    @GetMapping
    OrderQueries.Slice list(@RequestParam(required = false) String cursor,
                            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int limit,
                            Authentication authentication) {
        return queries.list(Caller.of(authentication), cursor, limit);
    }

    @Operation(summary = "Read one order")
    @GetMapping("/{id}")
    OrderView get(@PathVariable UUID id, Authentication authentication) {
        return OrderView.of(lifecycle.get(id, Caller.of(authentication)));
    }

    @Operation(summary = "Cancel an unpaid order and return its stock")
    @PostMapping("/{id}/cancel")
    OrderView cancel(@PathVariable UUID id, Authentication authentication) {
        return OrderView.of(lifecycle.cancel(id, Caller.of(authentication)));
    }

    @Operation(summary = "Ship a paid order (admin)")
    @PostMapping("/{id}/ship")
    OrderView ship(@PathVariable UUID id) {
        return OrderView.of(lifecycle.ship(id));
    }
}

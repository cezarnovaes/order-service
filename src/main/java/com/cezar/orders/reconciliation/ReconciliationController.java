package com.cezar.orders.reconciliation;

import com.cezar.orders.shared.DomainException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.Instant;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "Reconciliation")
@RestController
@RequestMapping("/api/v1/reconciliations")
class ReconciliationController {

    private static final int MAX_BYTES = 5 * 1024 * 1024;

    private final ReconciliationService service;

    ReconciliationController(ReconciliationService service) {
        this.service = service;
    }

    @Operation(summary = "Compare a gateway settlement file with our payments (admin)",
            description = "Body: CSV with the header gateway_reference,amount. The period is [from, to). "
                    + "In the demo, GET /api/v1/demo/settlement.csv returns one to paste here.")
    @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true, content = @Content(mediaType = "text/csv",
            schema = @Schema(type = "string"), examples = @ExampleObject("""
                    gateway_reference,amount
                    ch_1,19.90
                    """)))
    @PostMapping(consumes = "text/csv")
    ReconciliationService.Run reconcile(@RequestParam Instant from, @RequestParam Instant to, HttpServletRequest request)
            throws IOException {
        if (!from.isBefore(to) || from.isBefore(Instant.EPOCH) || to.isAfter(Instant.parse("2100-01-01T00:00:00Z"))) {
            throw new DomainException(HttpStatus.BAD_REQUEST, "INVALID_PERIOD", "'from' must be before 'to'");
        }
        byte[] content = request.getInputStream().readNBytes(MAX_BYTES + 1);
        if (content.length > MAX_BYTES) {
            throw new DomainException(HttpStatus.CONTENT_TOO_LARGE, "PAYLOAD_TOO_LARGE", "Files are limited to 5 MB");
        }
        return service.reconcile(from, to, content);
    }

    @Operation(summary = "Read a previous reconciliation (admin)",
            description = "Returns 500 discrepancies at a time; pass the last id as 'after' for more.")
    @GetMapping("/{id}")
    ReconciliationService.Run get(@PathVariable long id, @RequestParam(defaultValue = "0") long after) {
        return service.get(id, after);
    }
}

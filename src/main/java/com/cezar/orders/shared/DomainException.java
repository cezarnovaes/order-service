package com.cezar.orders.shared;

import java.util.Map;
import org.springframework.http.HttpStatus;

/** A business rule said no. Rendered as an RFC 9457 problem with a stable, machine-readable {@code code}. */
public class DomainException extends RuntimeException {

    private final HttpStatus status;
    private final String code;
    private final transient Map<String, Object> details;

    public DomainException(HttpStatus status, String code, String message, Map<String, Object> details) {
        super(message);
        this.status = status;
        this.code = code;
        this.details = details;
    }

    public DomainException(HttpStatus status, String code, String message) {
        this(status, code, message, Map.of());
    }

    public static DomainException notFound(String what) {
        return new DomainException(HttpStatus.NOT_FOUND, "NOT_FOUND", what + " not found");
    }

    public HttpStatus status() {
        return status;
    }

    public String code() {
        return code;
    }

    public Map<String, Object> details() {
        return details;
    }
}

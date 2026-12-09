package com.cezar.orders.shared;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerExceptionResolver;

/**
 * Strangers can reach login and sign-up, and field sizes are only checked once the whole body is in memory.
 * The two endpoints that read raw bytes set a limit of their own.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class BodyLimitFilter extends OncePerRequestFilter {

    private static final int MAX_BYTES = 64 * 1024;

    private final HandlerExceptionResolver errors;

    BodyLimitFilter(@Qualifier("handlerExceptionResolver") HandlerExceptionResolver errors) {
        this.errors = errors;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path.equals("/api/v1/reconciliations") || path.equals("/api/v1/webhooks/payments");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (request.getContentLengthLong() > MAX_BYTES) {
            errors.resolveException(request, response, null,
                    new DomainException(HttpStatus.CONTENT_TOO_LARGE, "PAYLOAD_TOO_LARGE", "Requests are limited to 64 KB"));
        } else if (request.getHeader("Transfer-Encoding") != null) {
            errors.resolveException(request, response, null,
                    new DomainException(HttpStatus.LENGTH_REQUIRED, "LENGTH_REQUIRED", "Send a Content-Length"));
        } else {
            chain.doFilter(request, response);
        }
    }
}

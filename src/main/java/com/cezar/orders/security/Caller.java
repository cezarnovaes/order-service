package com.cezar.orders.security;

import org.springframework.security.core.Authentication;

/** Who is calling, reduced to what the business code needs. */
public record Caller(long accountId, boolean admin) {

    public static Caller of(Authentication authentication) {
        boolean admin = authentication.getAuthorities().stream()
                .anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
        return new Caller(Long.parseLong(authentication.getName()), admin);
    }
}

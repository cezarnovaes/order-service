package com.cezar.orders.security;

import com.cezar.orders.shared.DomainException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "Authentication")
@RestController
@RequestMapping("/api/v1/auth")
class AuthController {

    private final JdbcClient jdbc;
    private final PasswordEncoder passwords;
    private final JwtEncoder jwts;
    private final JwtProperties properties;
    private final Clock clock;
    private final String decoyHash;

    AuthController(JdbcClient jdbc, PasswordEncoder passwords, JwtEncoder jwts, JwtProperties properties, Clock clock) {
        this.jdbc = jdbc;
        this.passwords = passwords;
        this.jwts = jwts;
        this.properties = properties;
        this.clock = clock;
        this.decoyHash = passwords.encode("decoy");
    }

    record Credentials(@NotBlank @Size(max = 254) String email, @NotBlank @Size(max = 72) String password) {

        /** Records print every component; a password must never reach a log. */
        @Override
        public String toString() {
            return "Credentials[email=" + email + "]";
        }
    }

    record Token(String accessToken, String tokenType, long expiresIn) {
    }

    private record Account(long id, String passwordHash, String role) {
    }

    @Operation(summary = "Exchange e-mail and password for a bearer token")
    @PostMapping("/token")
    Token token(@Valid @RequestBody Credentials credentials) {
        Account account = jdbc.sql("select id, password_hash, role from accounts where email = :email")
                .param("email", credentials.email().toLowerCase(Locale.ROOT))
                .query(Account.class)
                .optional()
                .orElse(null);
        // Always verify one hash, so response time does not reveal which e-mails exist. (Sign-up does reveal
        // it, but there every wrong guess leaves an account behind.)
        boolean matches = passwords.matches(credentials.password(), account == null ? decoyHash : account.passwordHash());
        if (account == null || !matches) {
            throw new DomainException(HttpStatus.UNAUTHORIZED, "BAD_CREDENTIALS", "Wrong e-mail or password");
        }
        Instant now = clock.instant();
        var claims = JwtClaimsSet.builder()
                .issuer(SecurityConfig.ISSUER)
                .subject(Long.toString(account.id()))
                .claim("roles", List.of(account.role()))
                .issuedAt(now)
                .expiresAt(now.plus(properties.ttl()))
                .build();
        var header = JwsHeader.with(MacAlgorithm.HS256).build();
        String token = jwts.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
        return new Token(token, "Bearer", properties.ttl().toSeconds());
    }
}

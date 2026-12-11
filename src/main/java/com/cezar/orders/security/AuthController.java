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
import org.springframework.http.HttpStatus;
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

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AuthController.class);

    private final Accounts accounts;
    private final PasswordChecks passwords;
    private final JwtEncoder jwts;
    private final JwtProperties properties;
    private final Clock clock;
    private final String decoyHash;

    AuthController(Accounts accounts, PasswordChecks passwords, PasswordEncoder encoder, JwtEncoder jwts,
                   JwtProperties properties, Clock clock) {
        this.accounts = accounts;
        this.passwords = passwords;
        this.jwts = jwts;
        this.properties = properties;
        this.clock = clock;
        this.decoyHash = encoder.encode("decoy");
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

    @Operation(summary = "Exchange e-mail and password for a bearer token")
    @PostMapping("/token")
    Token token(@Valid @RequestBody Credentials credentials) {
        Accounts.Account account = accounts.byEmail(credentials.email()).orElse(null);
        // Always verify one hash, so response time does not reveal which e-mails exist. (Sign-up does reveal
        // it, but there every wrong guess leaves an account behind.)
        boolean matches = passwords.matches(credentials.password(), account == null ? decoyHash : account.passwordHash());
        if (account == null || !matches) {
            log.info("Sign-in refused: wrong e-mail or password"); // no address: the log is not a list of who tried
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

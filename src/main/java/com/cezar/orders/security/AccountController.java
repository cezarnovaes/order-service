package com.cezar.orders.security;

import com.cezar.orders.shared.DomainException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.nio.charset.StandardCharsets;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "Authentication")
@RestController
@RequestMapping("/api/v1/accounts")
class AccountController {

    private final Accounts accounts;
    private final PasswordEncoder passwords;

    AccountController(Accounts accounts, PasswordEncoder passwords) {
        this.accounts = accounts;
        this.passwords = passwords;
    }

    /** BCrypt accepts at most 72 bytes, hence the odd maximum. */
    record NewAccount(@NotBlank @Email @Size(max = 254) String email, @NotBlank @Size(min = 8, max = 72) String password) {

        @Override
        public String toString() {
            return "NewAccount[email=" + email + "]";
        }
    }

    @Operation(summary = "Sign up as a customer")
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    void signUp(@Valid @RequestBody NewAccount body) {
        if (body.password().getBytes(StandardCharsets.UTF_8).length > 72) { // @Size counts characters, and "é" is two bytes
            throw new DomainException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "The password is too long");
        }
        if (!accounts.create(body.email(), passwords.encode(body.password()), "CUSTOMER")) {
            throw new DomainException(HttpStatus.CONFLICT, "EMAIL_TAKEN", "There is already an account with this e-mail");
        }
    }
}

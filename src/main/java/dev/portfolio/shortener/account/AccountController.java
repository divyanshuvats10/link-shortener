package dev.portfolio.shortener.account;

import dev.portfolio.shortener.error.ApiError;
import dev.portfolio.shortener.security.ApiKeys;
import dev.portfolio.shortener.security.TokenService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.util.List;
import java.util.Locale;

@RestController
public class AccountController {

    private static final int BCRYPT_MAX_BYTES = 72;

    private final AccountRepository accounts;
    private final PasswordEncoder passwordEncoder;
    private final AuthenticationManager authenticationManager;
    private final TokenService tokens;

    public AccountController(AccountRepository accounts, PasswordEncoder passwordEncoder,
                             AuthenticationManager authenticationManager, TokenService tokens) {
        this.accounts = accounts;
        this.passwordEncoder = passwordEncoder;
        this.authenticationManager = authenticationManager;
        this.tokens = tokens;
    }

    public record RegisterRequest(@NotBlank @Email @Size(max = 254) String email,
                                  @NotBlank @Size(min = 8, max = BCRYPT_MAX_BYTES) String password) {
    }

    public record LoginRequest(@NotBlank String email, @NotBlank String password) {
    }

    public record TokenResponse(String token, long expiresInSeconds) {
    }

    public record ApiKeyResponse(String apiKey) {
    }

    @PostMapping("/api/auth/register")
    public ResponseEntity<?> register(@Valid @RequestBody RegisterRequest request) {
        // BCrypt only takes 72 bytes; @Size counts characters, and non-ASCII ones take more than one byte.
        if (request.password().getBytes(StandardCharsets.UTF_8).length > BCRYPT_MAX_BYTES) {
            return ResponseEntity.badRequest().body(new ApiError("validation_failed", "Request body has invalid fields",
                    List.of(new ApiError.FieldProblem("password", "must be at most 72 bytes"))));
        }
        Account account;
        try {
            account = accounts.saveAndFlush(
                    new Account(normalise(request.email()), passwordEncoder.encode(request.password())));
        } catch (DataIntegrityViolationException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(ApiError.of("email_taken", "An account with this email already exists"));
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(tokenFor(account.getId().toString()));
    }

    @PostMapping("/api/auth/login")
    public ResponseEntity<?> login(@Valid @RequestBody LoginRequest request) {
        try {
            Authentication login = authenticationManager.authenticate(UsernamePasswordAuthenticationToken
                    .unauthenticated(normalise(request.email()), request.password()));
            return ResponseEntity.ok(tokenFor(login.getName()));
        } catch (AuthenticationException e) {
            // One message for unknown email and wrong password
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(ApiError.of("bad_credentials", "Wrong email or password"));
        }
    }

    /** Issues the account's API key, replacing any previous one. Only its hash is stored, so it is shown once. */
    @PostMapping("/api/account/api-key")
    public ResponseEntity<ApiKeyResponse> rotateApiKey(Principal principal) {
        Account account = accounts.findById(Long.valueOf(principal.getName())).orElseThrow();
        String apiKey = ApiKeys.generate();
        account.setApiKeyHash(ApiKeys.hash(apiKey));
        accounts.save(account);
        return ResponseEntity.status(HttpStatus.CREATED).body(new ApiKeyResponse(apiKey));
    }

    private TokenResponse tokenFor(String accountId) {
        return new TokenResponse(tokens.issue(accountId), tokens.ttl().toSeconds());
    }

    private static String normalise(String email) {
        return email.trim().toLowerCase(Locale.ROOT);
    }
}

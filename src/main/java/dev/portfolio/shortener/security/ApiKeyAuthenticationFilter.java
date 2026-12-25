package dev.portfolio.shortener.security;

import dev.portfolio.shortener.account.Account;
import dev.portfolio.shortener.account.AccountRepository;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

/** Authenticates scripts by X-API-Key. Requests without the header pass through to the JWT filter's result. */
class ApiKeyAuthenticationFilter extends OncePerRequestFilter {

    private final AccountRepository accounts;
    private final AuthenticationEntryPoint entryPoint;

    ApiKeyAuthenticationFilter(AccountRepository accounts, AuthenticationEntryPoint entryPoint) {
        this.accounts = accounts;
        this.entryPoint = entryPoint;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String apiKey = request.getHeader("X-API-Key");
        if (apiKey != null) {
            Optional<Account> account = accounts.findByApiKeyHash(ApiKeys.hash(apiKey));
            if (account.isEmpty()) {
                entryPoint.commence(request, response, new BadCredentialsException("Unknown API key"));
                return;
            }
            SecurityContext context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                    account.get().getId().toString(), null, List.of()));
            SecurityContextHolder.setContext(context);
        }
        chain.doFilter(request, response);
    }
}

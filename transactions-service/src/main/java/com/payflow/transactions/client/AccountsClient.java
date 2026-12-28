package com.payflow.transactions.client;

import com.payflow.transactions.security.JwtUtil;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryRegistry;
import java.math.BigDecimal;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * Thin wrapper over the {@link RestClient} pointed at the Accounts service, protected
 * by a Resilience4j {@link CircuitBreaker} and {@link Retry} (ignoring business 4xx
 * errors such as 422 insufficient funds). A 4xx or open circuit surfaces as a
 * {@link RestClientException}, which the transfer flow catches to mark the transaction FAILED.
 * Authenticates requests with accounts-service using a JWT signed with the shared secret.
 */
@Component
public class AccountsClient {

    private static final String CB_NAME = "accounts";

    private final RestClient restClient;
    private final JwtUtil jwtUtil;
    private final CircuitBreaker circuitBreaker;
    private final Retry retry;

    public AccountsClient(RestClient accountsClient,
                          JwtUtil jwtUtil,
                          CircuitBreakerRegistry circuitBreakerRegistry,
                          RetryRegistry retryRegistry) {
        this.restClient = accountsClient;
        this.jwtUtil = jwtUtil;
        this.circuitBreaker = circuitBreakerRegistry.circuitBreaker(CB_NAME);
        this.retry = retryRegistry.retry(CB_NAME);
    }

    public AccountView get(UUID accountId) {
        return executeProtected(() -> {
            String token = jwtUtil.generate("transactions-service", "SERVICE");
            return restClient.get()
                    .uri("/accounts/{id}", accountId)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                    .retrieve()
                    .body(AccountView.class);
        });
    }

    public AccountView debit(UUID accountId, BigDecimal amount) {
        return debit(accountId, amount, null);
    }

    public AccountView debit(UUID accountId, BigDecimal amount, String idempotencyKey) {
        return call("/accounts/{id}/debit", accountId, amount, idempotencyKey);
    }

    public AccountView credit(UUID accountId, BigDecimal amount) {
        return credit(accountId, amount, null);
    }

    public AccountView credit(UUID accountId, BigDecimal amount, String idempotencyKey) {
        return call("/accounts/{id}/credit", accountId, amount, idempotencyKey);
    }

    private AccountView call(String path, UUID accountId, BigDecimal amount, String idempotencyKey) {
        return executeProtected(() -> {
            String token = jwtUtil.generate("transactions-service", "SERVICE");
            var req = restClient.post()
                    .uri(path, accountId)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                    .contentType(MediaType.APPLICATION_JSON);
            if (idempotencyKey != null && !idempotencyKey.isBlank()) {
                req = req.header("Idempotency-Key", idempotencyKey.strip());
            }
            return req
                    .body(new AmountBody(amount))
                    .retrieve()
                    .body(AccountView.class);
        });
    }

    private <T> T executeProtected(Supplier<T> supplier) {
        Supplier<T> decorated = Retry.decorateSupplier(retry,
                CircuitBreaker.decorateSupplier(circuitBreaker, supplier));
        try {
            return decorated.get();
        } catch (CallNotPermittedException e) {
            throw new RestClientException("accounts-service circuit breaker is OPEN: " + e.getMessage(), e);
        }
    }

    private record AmountBody(BigDecimal amount) {}
}

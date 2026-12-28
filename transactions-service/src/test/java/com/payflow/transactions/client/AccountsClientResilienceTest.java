package com.payflow.transactions.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.payflow.transactions.security.JwtUtil;
import com.sun.net.httpserver.HttpServer;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

class AccountsClientResilienceTest {

    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private AccountsClient clientWithServer(int responseStatus, AtomicInteger hitCount) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/accounts/", ex -> {
            hitCount.incrementAndGet();
            ex.getRequestBody().readAllBytes();
            byte[] body = "{\"message\":\"err\"}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(responseStatus, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();

        CircuitBreakerConfig cbCfg = CircuitBreakerConfig.custom()
                .slidingWindowSize(4)
                .minimumNumberOfCalls(2)
                .failureRateThreshold(50)
                .waitDurationInOpenState(Duration.ofSeconds(30))
                .ignoreExceptions(
                        HttpClientErrorException.BadRequest.class,
                        HttpClientErrorException.NotFound.class,
                        HttpClientErrorException.Conflict.class,
                        HttpClientErrorException.UnprocessableEntity.class)
                .build();
        RetryConfig retryCfg = RetryConfig.custom()
                .maxAttempts(2)
                .waitDuration(Duration.ofMillis(10))
                .ignoreExceptions(
                        HttpClientErrorException.BadRequest.class,
                        HttpClientErrorException.NotFound.class,
                        HttpClientErrorException.Conflict.class,
                        HttpClientErrorException.UnprocessableEntity.class)
                .build();

        RestClient restClient = RestClient.builder()
                .baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
                .build();
        JwtUtil jwt = new JwtUtil("test-secret-must-be-at-least-32-characters-long");
        return new AccountsClient(restClient, jwt, CircuitBreakerRegistry.of(cbCfg), RetryRegistry.of(retryCfg));
    }

    @Test
    void opensCircuitAfterRepeatedServerFailures() throws IOException {
        AtomicInteger hits = new AtomicInteger();
        AccountsClient client = clientWithServer(503, hits);

        // First call retries once (2 failures) -> meets minimumNumberOfCalls=2 -> circuit opens.
        assertThatThrownBy(() -> client.debit(UUID.randomUUID(), BigDecimal.TEN, "k-1"))
                .isInstanceOf(RestClientException.class);
        int hitsWhenOpened = hits.get();

        // Next call fails fast with circuit OPEN without hitting the server.
        assertThatThrownBy(() -> client.debit(UUID.randomUUID(), BigDecimal.TEN, "k-2"))
                .isInstanceOf(RestClientException.class)
                .hasMessageContaining("circuit breaker is OPEN");
        assertThat(hits.get()).isEqualTo(hitsWhenOpened);
    }

    @Test
    void doesNotRetryOrOpenCircuitOnInsufficientFunds422() throws IOException {
        AtomicInteger hits = new AtomicInteger();
        AccountsClient client = clientWithServer(422, hits);

        for (int i = 0; i < 4; i++) {
            int idx = i;
            assertThatThrownBy(() -> client.debit(UUID.randomUUID(), BigDecimal.TEN, "k422-" + idx))
                    .isInstanceOf(HttpClientErrorException.UnprocessableEntity.class);
        }
        assertThat(hits.get()).isEqualTo(4); // 1 call per attempt, zero retries, circuit stayed closed
    }
}

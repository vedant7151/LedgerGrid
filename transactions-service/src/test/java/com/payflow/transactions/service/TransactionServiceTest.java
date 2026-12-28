package com.payflow.transactions.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.payflow.transactions.client.AccountView;
import com.payflow.transactions.client.AccountsClient;
import com.payflow.transactions.domain.Transaction;
import com.payflow.transactions.domain.TransactionStatus;
import com.payflow.transactions.domain.CompensationEntry;
import com.payflow.transactions.repository.CompensationEntryRepository;
import com.payflow.transactions.repository.TransactionRepository;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

@ExtendWith(MockitoExtension.class)
class TransactionServiceTest {

    @Mock
    private TransactionRepository repository;
    @Mock
    private AccountsClient accountsClient;
    @Mock
    private TransactionCompletionService completionService;
    @Mock
    private CompensationEntryRepository compensationQueue;
    @Mock
    private DevFaultService devFaultService;
    @Spy
    private MeterRegistry meterRegistry = new SimpleMeterRegistry();

    @InjectMocks
    private TransactionService service;

    @Test
    void rejectsTransferToSameAccount() {
        UUID account = UUID.randomUUID();

        assertThatThrownBy(() ->
                service.transfer(account, account, new BigDecimal("100"), null, null, null))
                .isInstanceOf(InvalidTransferException.class);
    }

    @Test
    void completedTransferMovesMoneyAndPublishesEvent() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        BigDecimal amount = new BigDecimal("100");

        // Simulate JPA assigning the @GeneratedValue id on first save.
        when(repository.save(any(Transaction.class))).thenAnswer(inv -> {
            Transaction t = inv.getArgument(0);
            if (t.getId() == null) {
                t.setId(UUID.randomUUID());
            }
            return t;
        });
        // The completion service (status + outbox row in one tx) has its own unit test.
        when(completionService.complete(any(Transaction.class), eq("INR"))).thenAnswer(inv -> {
            Transaction t = inv.getArgument(0);
            t.setStatus(TransactionStatus.COMPLETED);
            return t;
        });
        when(accountsClient.debit(eq(from), eq(amount), any(String.class)))
                .thenReturn(new AccountView(from, "Alice", new BigDecimal("900"), "INR", Instant.now()));
        when(accountsClient.credit(eq(to), eq(amount), any(String.class)))
                .thenReturn(new AccountView(to, "Bob", new BigDecimal("100"), "INR", Instant.now()));

        Transaction result = service.transfer(from, to, amount, "Food delivery", "Swiggy", null);

        assertThat(result.getStatus()).isEqualTo(TransactionStatus.COMPLETED);
        assertThat(result.getMerchant()).isEqualTo("Swiggy");
        verify(accountsClient).debit(from, amount, result.getId() + ":debit");
        verify(accountsClient).credit(to, amount, result.getId() + ":credit");
        // Completion (and its outbox event) is recorded exactly once; nothing publishes inline.
        verify(completionService).complete(any(Transaction.class), eq("INR"));
        assertThat(meterRegistry.counter("transactions.total", "status", "COMPLETED").count()).isEqualTo(1.0);
    }

    @Test
    void failedTransferRecordsFailedMetric() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        BigDecimal amount = new BigDecimal("100");

        when(repository.save(any(Transaction.class))).thenAnswer(inv -> {
            Transaction t = inv.getArgument(0);
            if (t.getId() == null) {
                t.setId(UUID.randomUUID());
            }
            return t;
        });
        when(accountsClient.debit(eq(from), eq(amount), any(String.class)))
                .thenThrow(new RestClientException("Connection refused"));

        assertThatThrownBy(() -> service.transfer(from, to, amount, "Test", null, null))
                .isInstanceOf(TransferFailedException.class);

        assertThat(meterRegistry.counter("transactions.total", "status", "FAILED").count()).isEqualTo(1.0);
        // A failed transfer must never produce an outbox event.
        verify(completionService, never()).complete(any(Transaction.class), any());
    }

    private void stubSaveAssignsId() {
        when(repository.save(any(Transaction.class))).thenAnswer(inv -> {
            Transaction t = inv.getArgument(0);
            if (t.getId() == null) {
                t.setId(UUID.randomUUID());
            }
            return t;
        });
    }

    @Test
    void failedRefundIsQueuedForRetryInsteadOfOnlyLogged() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        BigDecimal amount = new BigDecimal("100");
        stubSaveAssignsId();
        when(accountsClient.debit(eq(from), eq(amount), any(String.class)))
                .thenReturn(new AccountView(from, "Alice", new BigDecimal("900"), "INR", Instant.now()));
        // credit to the receiver fails, and so does the compensating refund to the sender
        when(accountsClient.credit(any(UUID.class), eq(amount), any(String.class)))
                .thenThrow(new RestClientException("accounts down"));

        assertThatThrownBy(() -> service.transfer(from, to, amount, "x", null, null))
                .isInstanceOf(TransferFailedException.class);

        org.mockito.ArgumentCaptor<CompensationEntry> cap = org.mockito.ArgumentCaptor.forClass(CompensationEntry.class);
        verify(compensationQueue).save(cap.capture());
        assertThat(cap.getValue().getTransactionId()).isNotNull();
        assertThat(cap.getValue().getReason()).contains("accounts down");
        assertThat(cap.getValue().getAttemptCount()).isZero();
        verify(accountsClient).credit(from, amount, cap.getValue().getTransactionId() + ":refund");
        assertThat(meterRegistry.counter("compensation.queued").count()).isEqualTo(1.0);
    }

    @Test
    void successfulRefundIsNotQueued() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        BigDecimal amount = new BigDecimal("100");
        stubSaveAssignsId();
        when(accountsClient.debit(eq(from), eq(amount), any(String.class)))
                .thenReturn(new AccountView(from, "Alice", new BigDecimal("900"), "INR", Instant.now()));
        when(accountsClient.credit(eq(to), eq(amount), any(String.class)))
                .thenThrow(new RestClientException("receiver unavailable"));
        when(accountsClient.credit(eq(from), eq(amount), any(String.class)))
                .thenReturn(new AccountView(from, "Alice", new BigDecimal("1000"), "INR", Instant.now()));

        assertThatThrownBy(() -> service.transfer(from, to, amount, "x", null, null))
                .isInstanceOf(TransferFailedException.class);

        verify(compensationQueue, never()).save(any(CompensationEntry.class));
    }

    @Test
    void concurrentDuplicateIdempotencyKeyReturnsWinnerWithoutMovingMoney() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        BigDecimal amount = new BigDecimal("100");
        String key = "concurrent-key-1";

        Transaction winner = new Transaction();
        winner.setId(UUID.randomUUID());
        winner.setFromAccount(from);
        winner.setToAccount(to);
        winner.setAmount(amount);
        winner.setStatus(TransactionStatus.PENDING);
        winner.setIdempotencyKey(key);

        // First pre-check misses (both threads raced past it); save hits unique constraint; re-fetch finds winner.
        when(repository.findByIdempotencyKey(key))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(winner));
        when(repository.save(any(Transaction.class)))
                .thenThrow(new DataIntegrityViolationException("uk_transactions_idempotency_key"));

        Transaction result = service.transfer(from, to, amount, "Race", "TestMart", key);

        assertThat(result.getId()).isEqualTo(winner.getId());
        verify(accountsClient, never()).debit(any(), any(), any());
        verify(accountsClient, never()).credit(any(), any(), any());
        verify(completionService, never()).complete(any(), any());
        verify(compensationQueue, never()).save(any());
        assertThat(meterRegistry.counter("transactions.total", "status", "COMPLETED").count()).isZero();
    }

    @Test
    void blankIdempotencyKeyIsNormalizedToNull() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        BigDecimal amount = new BigDecimal("50");
        org.mockito.ArgumentCaptor<Transaction> cap = org.mockito.ArgumentCaptor.forClass(Transaction.class);
        stubSaveAssignsId();
        when(accountsClient.debit(eq(from), eq(amount), any(String.class)))
                .thenReturn(new AccountView(from, "Alice", new BigDecimal("950"), "INR", Instant.now()));
        when(accountsClient.credit(eq(to), eq(amount), any(String.class)))
                .thenReturn(new AccountView(to, "Bob", new BigDecimal("50"), "INR", Instant.now()));
        when(completionService.complete(any(Transaction.class), eq("INR"))).thenAnswer(inv -> inv.getArgument(0));

        service.transfer(from, to, amount, "Test", null, "   ");

        verify(repository).save(cap.capture());
        assertThat(cap.getValue().getIdempotencyKey()).isNull();
        verify(repository, never()).findByIdempotencyKey(any());
    }

    @Test
    void rejectsCurrencyMismatchBeforeOpeningOrDebiting() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        when(accountsClient.get(from))
                .thenReturn(new AccountView(from, "Alice", new BigDecimal("1000"), "USD", Instant.now()));
        when(accountsClient.get(to))
                .thenReturn(new AccountView(to, "Bob", new BigDecimal("100"), "INR", Instant.now()));

        assertThatThrownBy(() -> service.transfer(from, to, new BigDecimal("50"), "FX", null, "fx-key"))
                .isInstanceOf(InvalidTransferException.class)
                .hasMessageContaining("Currency mismatch");

        verify(repository, never()).save(any());
        verify(accountsClient, never()).debit(any(), any(), any());
        verify(accountsClient, never()).credit(any(), any(), any());
    }

    @Test
    void retriesOnOptimisticLockConflictAndSucceeds() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        BigDecimal amount = new BigDecimal("100");
        stubSaveAssignsId();
        when(accountsClient.get(from))
                .thenReturn(new AccountView(from, "Alice", new BigDecimal("900"), "INR", Instant.now()));
        when(accountsClient.get(to))
                .thenReturn(new AccountView(to, "Bob", new BigDecimal("100"), "INR", Instant.now()));
        RestClientResponseException conflict = new RestClientResponseException(
                "409 Conflict", HttpStatus.CONFLICT.value(), "Conflict", null, null, null);
        when(accountsClient.debit(eq(from), eq(amount), any(String.class)))
                .thenThrow(conflict)
                .thenReturn(new AccountView(from, "Alice", new BigDecimal("800"), "INR", Instant.now()));
        when(accountsClient.credit(eq(to), eq(amount), any(String.class)))
                .thenReturn(new AccountView(to, "Bob", new BigDecimal("200"), "INR", Instant.now()));
        when(completionService.complete(any(Transaction.class), eq("INR"))).thenAnswer(inv -> {
            Transaction t = inv.getArgument(0);
            t.setStatus(TransactionStatus.COMPLETED);
            return t;
        });

        Transaction result = service.transfer(from, to, amount, "Retry test", null, null);

        assertThat(result.getStatus()).isEqualTo(TransactionStatus.COMPLETED);
        verify(accountsClient, times(2)).debit(eq(from), eq(amount), eq(result.getId() + ":debit"));
    }

    @Test
    void doesNotRetryNonConflictClientError() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        BigDecimal amount = new BigDecimal("100");
        stubSaveAssignsId();
        RestClientResponseException insufficientFunds = new RestClientResponseException(
                "422 Unprocessable Entity", HttpStatus.UNPROCESSABLE_ENTITY.value(), "Unprocessable Entity", null, null, null);
        when(accountsClient.debit(eq(from), eq(amount), any(String.class)))
                .thenThrow(insufficientFunds);

        assertThatThrownBy(() -> service.transfer(from, to, amount, "No retry", null, null))
                .isInstanceOf(TransferFailedException.class);

        verify(accountsClient, times(1)).debit(eq(from), eq(amount), any(String.class));
    }

    @Test
    void givesUpAfterMaxConflictRetriesAndMarksFailed() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        BigDecimal amount = new BigDecimal("100");
        stubSaveAssignsId();
        RestClientResponseException conflict = new RestClientResponseException(
                "409 Conflict", HttpStatus.CONFLICT.value(), "Conflict", null, null, null);
        when(accountsClient.debit(eq(from), eq(amount), any(String.class)))
                .thenThrow(conflict);

        assertThatThrownBy(() -> service.transfer(from, to, amount, "Always 409", null, null))
                .isInstanceOf(TransferFailedException.class);

        verify(accountsClient, times(1 + TransactionService.MAX_CONFLICT_RETRIES))
                .debit(eq(from), eq(amount), any(String.class));
    }

    @Test
    void returnsUpstreamUnavailableWhenAccountsLookupFails() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        when(accountsClient.get(from))
                .thenThrow(new RestClientException("accounts-service circuit breaker is OPEN"));

        assertThatThrownBy(() -> service.transfer(from, to, new BigDecimal("50"), "Outage", null, null))
                .isInstanceOf(UpstreamUnavailableException.class)
                .hasMessageContaining("Accounts service unavailable");

        verify(repository, never()).save(any());
    }

    @Test
    void returnsInvalidTransferWhenAccountsLookupReturns404() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        when(accountsClient.get(from))
                .thenThrow(new RestClientResponseException(
                        "404 Not Found", HttpStatus.NOT_FOUND.value(), "Not Found", null, null, null));

        assertThatThrownBy(() -> service.transfer(from, to, new BigDecimal("50"), "Missing", null, null))
                .isInstanceOf(InvalidTransferException.class);

        verify(repository, never()).save(any());
    }
}

package com.payflow.transactions.service;

import com.payflow.transactions.client.AccountView;
import com.payflow.transactions.client.AccountsClient;
import com.payflow.transactions.domain.CompensationEntry;
import com.payflow.transactions.domain.Transaction;
import com.payflow.transactions.domain.TransactionStatus;
import com.payflow.transactions.repository.CompensationEntryRepository;
import com.payflow.transactions.repository.TransactionRepository;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/**
 * The two-hop transfer: a synchronous debit/credit against Accounts over REST,
 * followed by an asynchronous event to Kafka once (and only once) the money has
 * actually moved. The event goes through the transactional outbox: it is saved in
 * the same DB transaction as the COMPLETED status and published later by
 * OutboxPublisher. Deliberately not wrapped in a single JPA transaction — each
 * status change is committed on its own so a FAILED transfer is still recorded
 * even though the request ultimately throws.
 */
@Service
public class TransactionService {

    private static final Logger log = LoggerFactory.getLogger(TransactionService.class);
    /** Max retries on optimistic-lock 409 Conflict from accounts-service. */
    static final int MAX_CONFLICT_RETRIES = 3;

    private final TransactionRepository repository;
    private final AccountsClient accountsClient;
    private final TransactionCompletionService completionService;
    private final CompensationEntryRepository compensationQueue;
    private final DevFaultService devFaultService;
    private final MeterRegistry meterRegistry;

    public TransactionService(TransactionRepository repository,
                              AccountsClient accountsClient,
                              TransactionCompletionService completionService,
                              CompensationEntryRepository compensationQueue,
                              DevFaultService devFaultService,
                              MeterRegistry meterRegistry) {
        this.repository = repository;
        this.accountsClient = accountsClient;
        this.completionService = completionService;
        this.compensationQueue = compensationQueue;
        this.devFaultService = devFaultService;
        this.meterRegistry = meterRegistry;
    }

    public Transaction transfer(UUID fromAccount, UUID toAccount, BigDecimal amount,
                                String description, String merchant, String idempotencyKey) {
        // DEV: One-shot simulated failure. Fires BEFORE the idempotency pre-check so
        // that no DB row is written on this attempt. A retry with the same key will
        // find nothing in the pre-check and process the transfer normally — exactly once.
        if (devFaultService.shouldFail()) {
            throw new SimulatedBackendException(
                    "DEV: Simulated backend failure (one-shot). Retry with the same Idempotency-Key.");
        }

        String normalizedKey = normalizeKey(idempotencyKey);

        // Idempotency: a retried request with a known key returns the original result
        // rather than moving money a second time.
        if (normalizedKey != null) {
            Optional<Transaction> existing = repository.findByIdempotencyKey(normalizedKey);
            if (existing.isPresent()) {
                log.info("Idempotency-Key {} already seen; returning existing transaction {}",
                        normalizedKey, existing.get().getId());
                return existing.get();
            }
        }

        if (fromAccount.equals(toAccount)) {
            throw new InvalidTransferException("fromAccount and toAccount must be different");
        }

        validateCurrencyMatch(fromAccount, toAccount);

        OpenResult open = openPending(fromAccount, toAccount, amount, description, merchant, normalizedKey);
        if (!open.created()) {
            // Lost a concurrent race on the unique idempotency key: return the winner's
            // row immediately without executing debit, credit, or completion a second time.
            log.info("Concurrent Idempotency-Key {} already created transaction {}; returning existing row",
                    normalizedKey, open.transaction().getId());
            return open.transaction();
        }
        Transaction txn = open.transaction();
        UUID txnId = txn.getId();

        // Hop 1 (synchronous): debit the sender. Retries on 409 optimistic-lock conflict
        // (safe because AccountsClient sends the deterministic <txnId>:debit key).
        AccountView debited;
        try {
            debited = callWithConflictRetry(
                    () -> accountsClient.debit(fromAccount, amount, txnId + ":debit"),
                    "debit", txnId);
        } catch (RestClientException e) {
            return markFailed(txn, "debit failed: " + e.getMessage());
        }

        // Hop 2 (synchronous): credit the receiver. If this fails after the debit
        // succeeded, compensate by refunding the sender so money is never lost.
        try {
            callWithConflictRetry(
                    () -> accountsClient.credit(toAccount, amount, txnId + ":credit"),
                    "credit", txnId);
        } catch (RestClientException e) {
            compensate(txn, fromAccount, amount);
            return markFailed(txn, "credit failed: " + e.getMessage());
        }

        // COMPLETED status + outbox event commit atomically; the Kafka publish happens later
        // in OutboxPublisher, so a crash right here cannot lose the event.
        txn = completionService.complete(txn, debited.currency());
        meterRegistry.counter("transactions.total", "status", "COMPLETED").increment();
        return txn;
    }

    private OpenResult openPending(UUID fromAccount, UUID toAccount, BigDecimal amount,
                                   String description, String merchant, String idempotencyKey) {
        Transaction txn = new Transaction();
        txn.setFromAccount(fromAccount);
        txn.setToAccount(toAccount);
        txn.setAmount(amount);
        txn.setDescription(description);
        txn.setMerchant(merchant);
        txn.setStatus(TransactionStatus.PENDING);
        txn.setIdempotencyKey(idempotencyKey);
        try {
            return new OpenResult(repository.save(txn), true);
        } catch (DataIntegrityViolationException e) {
            if (idempotencyKey == null) {
                throw e;
            }
            // Lost a race on the unique idempotency key; signal caller NOT to move money.
            Transaction winner = repository.findByIdempotencyKey(idempotencyKey)
                    .orElseThrow(() -> e);
            return new OpenResult(winner, false);
        }
    }

    private static String normalizeKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return null;
        }
        return idempotencyKey.strip();
    }

    private record OpenResult(Transaction transaction, boolean created) {}

    private Transaction markFailed(Transaction txn, String reason) {
        log.warn("Transaction {} failed: {}", txn.getId(), reason);
        txn.setStatus(TransactionStatus.FAILED);
        txn.setFailureReason(reason);
        Transaction saved = repository.save(txn);
        meterRegistry.counter("transactions.total", "status", "FAILED").increment();
        throw new TransferFailedException(saved, reason);
    }

    /**
     * Refund the sender after a failed credit. If the refund itself fails, the debit is
     * still outstanding, so it goes onto the compensation queue for CompensationRetryJob
     * instead of only being logged.
     */
    private void validateCurrencyMatch(UUID fromAccount, UUID toAccount) {
        AccountView fromView;
        AccountView toView;
        try {
            fromView = accountsClient.get(fromAccount);
            toView = accountsClient.get(toAccount);
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().is4xxClientError()) {
                throw new InvalidTransferException("Unable to validate account currencies: " + e.getMessage());
            }
            throw new UpstreamUnavailableException("Accounts service unavailable: " + e.getMessage(), e);
        } catch (RestClientException e) {
            throw new UpstreamUnavailableException("Accounts service unavailable: " + e.getMessage(), e);
        }
        if (fromView != null && toView != null
                && fromView.currency() != null && toView.currency() != null
                && !fromView.currency().equalsIgnoreCase(toView.currency())) {
            throw new InvalidTransferException(
                    "Currency mismatch: cannot transfer from " + fromView.currency()
                            + " account to " + toView.currency() + " account");
        }
    }

    /**
     * Retries optimistic-lock {@code 409 Conflict} responses from accounts-service with
     * short exponential jittered backoff. Safe because debit/credit/refund calls carry
     * deterministic idempotency keys. Non-409 failures propagate immediately.
     */
    private <T> T callWithConflictRetry(Supplier<T> call, String operation, UUID txnId) {
        for (int attempt = 1; ; attempt++) {
            try {
                return call.get();
            } catch (RestClientResponseException e) {
                boolean isConflict = e.getStatusCode().value() == HttpStatus.CONFLICT.value();
                if (!isConflict || attempt > MAX_CONFLICT_RETRIES) {
                    throw e;
                }
                log.warn("accounts-service returned 409 on {} for txn {} (retry {}/{}), backing off",
                        operation, txnId, attempt, MAX_CONFLICT_RETRIES);
                conflictBackoff(attempt);
            }
        }
    }

    private static void conflictBackoff(int attempt) {
        try {
            long ceilingMs = 20L << Math.min(attempt - 1, 3); // 20, 40, 80ms
            Thread.sleep(ThreadLocalRandom.current().nextLong(5, ceilingMs + 1));
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private void compensate(Transaction txn, UUID fromAccount, BigDecimal amount) {
        try {
            callWithConflictRetry(
                    () -> accountsClient.credit(fromAccount, amount, txn.getId() + ":refund"),
                    "refund", txn.getId());
        } catch (RestClientException e) {
            log.error("Compensating refund to {} failed, queueing for retry: {}", fromAccount, e.getMessage());
            try {
                CompensationEntry entry = new CompensationEntry();
                entry.setTransactionId(txn.getId());
                entry.setReason(e.getMessage() == null ? "refund failed" : e.getMessage());
                entry.setLastAttemptedAt(Instant.now());
                compensationQueue.save(entry);
                meterRegistry.counter("compensation.queued").increment();
            } catch (RuntimeException queueError) {
                // Nothing left to fall back on: make it impossible to miss in the logs.
                log.error("COULD NOT QUEUE COMPENSATION for transaction {} (sender {} owed {}): {}",
                        txn.getId(), fromAccount, amount, queueError.getMessage());
            }
        }
    }

    public Transaction get(UUID id) {
        return repository.findById(id)
                .orElseThrow(() -> new TransactionNotFoundException(id));
    }
}

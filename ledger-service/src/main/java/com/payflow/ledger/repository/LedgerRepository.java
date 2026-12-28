package com.payflow.ledger.repository;

import com.payflow.ledger.domain.LedgerEntry;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface LedgerRepository extends JpaRepository<LedgerEntry, UUID> {

    List<LedgerEntry> findAllByOrderByRecordedAtDesc();

    Page<LedgerEntry> findAllByOrderByRecordedAtDesc(Pageable pageable);

    /** Entries where the account is either the sender or the receiver, newest first. */
    List<LedgerEntry> findByFromAccountOrToAccountOrderByRecordedAtDesc(UUID fromAccount, UUID toAccount);

    Page<LedgerEntry> findByFromAccountOrToAccountOrderByRecordedAtDesc(
            UUID fromAccount, UUID toAccount, Pageable pageable);

    /** Bounded rolling history (last 50 entries) for sender amount-outlier detection. */
    List<LedgerEntry> findTop50ByFromAccountOrderByRecordedAtDesc(UUID fromAccount);

    /** Count of sender transactions in the frequency window without loading full history. */
    long countByFromAccountAndRecordedAtGreaterThanEqual(UUID fromAccount, Instant since);

    /** Entries recorded since the given timestamp, for on-demand reporting. */
    List<LedgerEntry> findByRecordedAtGreaterThanEqualOrderByRecordedAtDesc(Instant cutoff);

    boolean existsByTransactionId(UUID transactionId);

    /** Tail of the hash chain — the entry a new one links back to. */
    Optional<LedgerEntry> findTopByOrderByChainIndexDesc();

    /** Chain entries in write order, paged for bounded-memory verification. */
    Page<LedgerEntry> findAllByOrderByChainIndexAsc(Pageable pageable);
}

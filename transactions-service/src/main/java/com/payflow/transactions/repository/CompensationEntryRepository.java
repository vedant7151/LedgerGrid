package com.payflow.transactions.repository;

import com.payflow.transactions.domain.CompensationEntry;
import com.payflow.transactions.domain.CompensationStatus;
import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.QueryHints;

public interface CompensationEntryRepository extends JpaRepository<CompensationEntry, UUID> {

    List<CompensationEntry> findByStatusOrderByLastAttemptedAtAsc(CompensationStatus status);

    /** Claims a batch using {@code FOR UPDATE SKIP LOCKED} so replicas don't double-retry. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints(@QueryHint(name = "jakarta.persistence.lock.timeout", value = "-2"))
    List<CompensationEntry> findByStatusOrderByLastAttemptedAtAsc(CompensationStatus status, Pageable pageable);
}

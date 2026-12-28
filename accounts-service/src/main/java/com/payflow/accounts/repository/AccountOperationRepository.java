package com.payflow.accounts.repository;

import com.payflow.accounts.domain.AccountOperation;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AccountOperationRepository extends JpaRepository<AccountOperation, UUID> {

    Optional<AccountOperation> findByIdempotencyKey(String idempotencyKey);
}

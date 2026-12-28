package com.payflow.accounts.service;

import com.payflow.accounts.config.CacheConfig;
import com.payflow.accounts.domain.Account;
import com.payflow.accounts.domain.AccountOperation;
import com.payflow.accounts.domain.AccountOperationType;
import com.payflow.accounts.repository.AccountOperationRepository;
import com.payflow.accounts.repository.AccountRepository;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AccountService {

    private final AccountRepository accountRepository;
    private final AccountOperationRepository operationRepository;

    public AccountService(AccountRepository accountRepository,
                          AccountOperationRepository operationRepository) {
        this.accountRepository = accountRepository;
        this.operationRepository = operationRepository;
    }

    @Transactional
    public Account create(String ownerName, BigDecimal initialBalance, String currency) {
        Account account = new Account();
        account.setOwnerName(ownerName);
        account.setBalance(initialBalance != null ? initialBalance : BigDecimal.ZERO);
        if (currency != null && !currency.isBlank()) {
            account.setCurrency(currency);
        }
        return accountRepository.save(account);
    }

    @Transactional(readOnly = true)
    public List<Account> list() {
        return accountRepository.findAllByOrderByOwnerNameAsc();
    }

    @Transactional(readOnly = true)
    public Account get(UUID id) {
        return accountRepository.findById(id)
                .orElseThrow(() -> new AccountNotFoundException(id));
    }

    /**
     * Cached read used by the GET endpoint. On a hit the account is served from
     * Redis without touching Postgres; every write evicts the key (see credit/debit),
     * so a balance change is never served stale. The write path deliberately uses the
     * uncached {@link #get} so it always mutates a fresh, managed entity.
     */
    @Cacheable(cacheNames = CacheConfig.ACCOUNTS, key = "#id")
    public Account getCached(UUID id) {
        return get(id);
    }

    /** Add {@code amount} to the account balance. */
    @CacheEvict(cacheNames = CacheConfig.ACCOUNTS, key = "#id")
    @Transactional
    public Account credit(UUID id, BigDecimal amount) {
        return credit(id, amount, null);
    }

    /** Idempotent credit: repeating the same {@code idempotencyKey} returns the account without crediting twice. */
    @CacheEvict(cacheNames = CacheConfig.ACCOUNTS, key = "#id")
    @Transactional
    public Account credit(UUID id, BigDecimal amount, String idempotencyKey) {
        String key = normalizeKey(idempotencyKey);
        if (key != null) {
            Optional<AccountOperation> existing = operationRepository.findByIdempotencyKey(key);
            if (existing.isPresent()) {
                verifyMatchingOperation(existing.get(), id, AccountOperationType.CREDIT, amount);
                return get(id);
            }
        }
        Account account = get(id);
        account.setBalance(account.getBalance().add(amount));
        Account saved = accountRepository.save(account);
        if (key != null) {
            recordOperation(id, AccountOperationType.CREDIT, amount, key);
        }
        return saved;
    }

    /**
     * Subtract {@code amount} from the balance, rejecting the debit if it would go
     * negative. Throws {@link InsufficientFundsException} rather than persisting a
     * bad state — the funds check is authoritative here.
     */
    @CacheEvict(cacheNames = CacheConfig.ACCOUNTS, key = "#id")
    @Transactional
    public Account debit(UUID id, BigDecimal amount) {
        return debit(id, amount, null);
    }

    /** Idempotent debit: repeating the same {@code idempotencyKey} returns the account without debiting twice. */
    @CacheEvict(cacheNames = CacheConfig.ACCOUNTS, key = "#id")
    @Transactional
    public Account debit(UUID id, BigDecimal amount, String idempotencyKey) {
        String key = normalizeKey(idempotencyKey);
        if (key != null) {
            Optional<AccountOperation> existing = operationRepository.findByIdempotencyKey(key);
            if (existing.isPresent()) {
                verifyMatchingOperation(existing.get(), id, AccountOperationType.DEBIT, amount);
                return get(id);
            }
        }
        Account account = get(id);
        if (account.getBalance().compareTo(amount) < 0) {
            throw new InsufficientFundsException(id, account.getBalance(), amount);
        }
        account.setBalance(account.getBalance().subtract(amount));
        Account saved = accountRepository.save(account);
        if (key != null) {
            recordOperation(id, AccountOperationType.DEBIT, amount, key);
        }
        return saved;
    }

    private void recordOperation(UUID accountId, AccountOperationType type, BigDecimal amount, String key) {
        AccountOperation op = new AccountOperation();
        op.setAccountId(accountId);
        op.setOperationType(type);
        op.setAmount(amount);
        op.setIdempotencyKey(key);
        // Flush immediately so a unique-constraint collision rolls back the balance write in the same tx.
        operationRepository.saveAndFlush(op);
    }

    private static void verifyMatchingOperation(AccountOperation existing, UUID accountId,
                                                AccountOperationType type, BigDecimal amount) {
        if (!existing.getAccountId().equals(accountId)
                || existing.getOperationType() != type
                || existing.getAmount().compareTo(amount) != 0) {
            throw new IdempotencyConflictException(
                    "Idempotency-Key " + existing.getIdempotencyKey()
                            + " was already used for a different operation.");
        }
    }

    private static String normalizeKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return null;
        }
        return idempotencyKey.strip();
    }
}

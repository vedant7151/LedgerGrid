package com.payflow.accounts.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.payflow.accounts.domain.Account;
import com.payflow.accounts.domain.AccountOperation;
import com.payflow.accounts.domain.AccountOperationType;
import com.payflow.accounts.repository.AccountOperationRepository;
import com.payflow.accounts.repository.AccountRepository;
import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class AccountServiceTest {

    @Mock
    private AccountRepository accountRepository;
    @Mock
    private AccountOperationRepository operationRepository;

    @InjectMocks
    private AccountService accountService;

    private Account accountWithBalance(UUID id, String balance) {
        Account account = new Account();
        account.setId(id);
        account.setOwnerName("Test");
        account.setBalance(new BigDecimal(balance));
        account.setCurrency("INR");
        return account;
    }

    @Test
    void debitThrowsWhenBalanceIsInsufficient() {
        UUID id = UUID.randomUUID();
        when(accountRepository.findById(id)).thenReturn(Optional.of(accountWithBalance(id, "100.00")));

        assertThatThrownBy(() -> accountService.debit(id, new BigDecimal("500.00")))
                .isInstanceOf(InsufficientFundsException.class);

        // A rejected debit must not persist a changed balance.
        verify(accountRepository, never()).save(any());
    }

    @Test
    void debitReducesBalanceWhenSufficient() {
        UUID id = UUID.randomUUID();
        Account account = accountWithBalance(id, "100.00");
        when(accountRepository.findById(id)).thenReturn(Optional.of(account));
        when(accountRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        Account result = accountService.debit(id, new BigDecimal("30.00"));

        assertThat(result.getBalance()).isEqualByComparingTo("70.00");
    }

    @Test
    void creditAddsToBalance() {
        UUID id = UUID.randomUUID();
        Account account = accountWithBalance(id, "100.00");
        when(accountRepository.findById(id)).thenReturn(Optional.of(account));
        when(accountRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        Account result = accountService.credit(id, new BigDecimal("25.50"));

        assertThat(result.getBalance()).isEqualByComparingTo("125.50");
    }

    @Test
    void getThrowsWhenAccountMissing() {
        UUID id = UUID.randomUUID();
        when(accountRepository.findById(id)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> accountService.get(id))
                .isInstanceOf(AccountNotFoundException.class);
    }

    @Test
    void debitWithIdempotencyKeyRecordsOperationAndSkipsDuplicate() {
        UUID id = UUID.randomUUID();
        String key = "txn-1:debit";
        Account account = accountWithBalance(id, "100.00");
        when(operationRepository.findByIdempotencyKey(key)).thenReturn(Optional.empty());
        when(accountRepository.findById(id)).thenReturn(Optional.of(account));
        when(accountRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        Account first = accountService.debit(id, new BigDecimal("30.00"), key);
        assertThat(first.getBalance()).isEqualByComparingTo("70.00");

        ArgumentCaptor<AccountOperation> cap = ArgumentCaptor.forClass(AccountOperation.class);
        verify(operationRepository).saveAndFlush(cap.capture());
        assertThat(cap.getValue().getIdempotencyKey()).isEqualTo(key);
        assertThat(cap.getValue().getOperationType()).isEqualTo(AccountOperationType.DEBIT);

        // Retry with the same key returns current balance without debiting again.
        when(operationRepository.findByIdempotencyKey(key)).thenReturn(Optional.of(cap.getValue()));
        Account replay = accountService.debit(id, new BigDecimal("30.00"), key);
        assertThat(replay.getBalance()).isEqualByComparingTo("70.00");
        verify(accountRepository, org.mockito.Mockito.times(1)).save(any());
    }

    @Test
    void creditWithReusedKeyForDifferentAmountThrowsConflict() {
        UUID id = UUID.randomUUID();
        String key = "txn-2:credit";
        AccountOperation existing = new AccountOperation();
        existing.setIdempotencyKey(key);
        existing.setAccountId(id);
        existing.setOperationType(AccountOperationType.CREDIT);
        existing.setAmount(new BigDecimal("50.00"));
        when(operationRepository.findByIdempotencyKey(key)).thenReturn(Optional.of(existing));

        assertThatThrownBy(() -> accountService.credit(id, new BigDecimal("75.00"), key))
                .isInstanceOf(IdempotencyConflictException.class);

        verify(accountRepository, never()).save(any());
    }

    @Test
    void creditWithBlankKeyDoesNotRecordOperation() {
        UUID id = UUID.randomUUID();
        Account account = accountWithBalance(id, "100.00");
        when(accountRepository.findById(id)).thenReturn(Optional.of(account));
        when(accountRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        Account result = accountService.credit(id, new BigDecimal("10.00"), "   ");
        assertThat(result.getBalance()).isEqualByComparingTo("110.00");
        verify(operationRepository, never()).saveAndFlush(any());
    }
}

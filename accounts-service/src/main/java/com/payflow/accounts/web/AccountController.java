package com.payflow.accounts.web;

import com.payflow.accounts.domain.Account;
import com.payflow.accounts.service.AccountService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/accounts")
@Tag(name = "Accounts", description = "Account lifecycle and idempotent balance operations")
public class AccountController {

    private final AccountService accountService;

    public AccountController(AccountService accountService) {
        this.accountService = accountService;
    }

    @Operation(summary = "Create a new account")
    @PostMapping
    public ResponseEntity<AccountResponse> create(@Valid @RequestBody CreateAccountRequest request) {
        Account account = accountService.create(
                request.ownerName(), request.initialBalance(), request.currency());
        return ResponseEntity
                .created(URI.create("/accounts/" + account.getId()))
                .body(AccountResponse.from(account));
    }

    @Operation(summary = "List all accounts ordered by owner name")
    @GetMapping
    public List<AccountResponse> list() {
        return accountService.list().stream().map(AccountResponse::from).toList();
    }

    @Operation(summary = "Get an account by ID (cached)")
    @GetMapping("/{id}")
    public AccountResponse get(@PathVariable UUID id) {
        return AccountResponse.from(accountService.getCached(id));
    }

    @Operation(summary = "Credit an account (idempotent via Idempotency-Key header)")
    @PostMapping("/{id}/credit")
    public AccountResponse credit(
            @PathVariable UUID id,
            @Valid @RequestBody AmountRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        return AccountResponse.from(accountService.credit(id, request.amount(), idempotencyKey));
    }

    @Operation(summary = "Debit an account (idempotent via Idempotency-Key header)")
    @PostMapping("/{id}/debit")
    public AccountResponse debit(
            @PathVariable UUID id,
            @Valid @RequestBody AmountRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        return AccountResponse.from(accountService.debit(id, request.amount(), idempotencyKey));
    }
}

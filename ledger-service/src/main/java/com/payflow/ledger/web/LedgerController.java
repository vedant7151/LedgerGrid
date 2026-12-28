package com.payflow.ledger.web;

import com.payflow.ledger.service.LedgerReportService;
import com.payflow.ledger.service.LedgerService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Read-only access to the ledger. There are intentionally no write endpoints —
 * entries only ever arrive asynchronously via the Kafka consumer. Reads are served
 * from a Redis cache (see {@link LedgerService}).
 */
@RestController
@RequestMapping("/ledger")
@Tag(name = "Ledger", description = "Read-only hash-chained ledger, verification, and anomaly reports")
public class LedgerController {

    private final LedgerService ledgerService;
    private final LedgerReportService ledgerReportService;

    public LedgerController(LedgerService ledgerService, LedgerReportService ledgerReportService) {
        this.ledgerService = ledgerService;
        this.ledgerReportService = ledgerReportService;
    }

    @Operation(summary = "List ledger entries, newest first (cached for default page)")
    @GetMapping
    public List<LedgerEntryResponse> all(
            @RequestParam(name = "page", defaultValue = "0") int page,
            @RequestParam(name = "size", defaultValue = "100") int size) {
        if (page == 0 && size == 100) {
            return ledgerService.getAll().entries();
        }
        return ledgerService.getAll(page, size).entries();
    }

    @Operation(summary = "List ledger entries for a specific account (cached for default page)")
    @GetMapping("/account/{id}")
    public List<LedgerEntryResponse> byAccount(
            @PathVariable UUID id,
            @RequestParam(name = "page", defaultValue = "0") int page,
            @RequestParam(name = "size", defaultValue = "100") int size) {
        if (page == 0 && size == 100) {
            return ledgerService.getByAccount(id).entries();
        }
        return ledgerService.getByAccount(id, page, size).entries();
    }

    /**
     * Aggregated risk and anomaly detection report over a configurable timeframe (default 24h).
     * Protected by JWT auth like standard business endpoints.
     */
    @Operation(summary = "Generate an aggregate anomaly report with optional Gemini narrative")
    @GetMapping("/report")
    public LedgerReportResponse report(@RequestParam(name = "since", defaultValue = "24h") String since) {
        return ledgerReportService.generateReport(since);
    }

    /**
     * Re-derives every entry's hash from its content and walks the chain. Returns
     * {@code valid: false} with the offending entry if anything was altered,
     * deleted, or reordered after it was written.
     */
    @Operation(summary = "Verify SHA-256 hash-chain integrity across all ledger entries (public)")
    @GetMapping("/verify")
    public ChainVerificationResult verify() {
        return ledgerService.verifyChain();
    }
}

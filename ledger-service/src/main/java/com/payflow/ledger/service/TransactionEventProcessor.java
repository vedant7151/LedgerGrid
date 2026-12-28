package com.payflow.ledger.service;

import com.payflow.ledger.categorizer.TransactionCategorizer;
import com.payflow.ledger.domain.LedgerEntry;
import com.payflow.ledger.event.TransactionEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Shared idempotent ingestion pipeline used by both the Kafka consumer and the
 * internal HTTP outbox endpoint ({@code outbox.transport=http}).
 */
@Service
public class TransactionEventProcessor {

    private static final Logger log = LoggerFactory.getLogger(TransactionEventProcessor.class);

    private final LedgerService ledgerService;
    private final TransactionCategorizer categorizer;

    public TransactionEventProcessor(LedgerService ledgerService,
                                     TransactionCategorizer categorizer) {
        this.ledgerService = ledgerService;
        this.categorizer = categorizer;
    }

    public boolean process(TransactionEvent event) {
        if (ledgerService.exists(event.transactionId())) {
            log.info("Ledger already has transaction {}; skipping", event.transactionId());
            return false;
        }
        String category = categorizer.categorize(event);
        LedgerEntry entry = new LedgerEntry();
        entry.setTransactionId(event.transactionId());
        entry.setFromAccount(event.fromAccount());
        entry.setToAccount(event.toAccount());
        entry.setAmount(event.amount());
        entry.setCurrency(event.currency());
        entry.setDescription(event.description());
        entry.setMerchant(event.merchant());
        entry.setCategory(category);
        ledgerService.record(entry);
        log.info("Recorded ledger entry for transaction {} (category={})",
                event.transactionId(), category);
        return true;
    }
}

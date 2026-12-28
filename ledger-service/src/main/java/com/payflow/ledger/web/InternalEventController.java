package com.payflow.ledger.web;

import com.payflow.ledger.event.TransactionEvent;
import com.payflow.ledger.service.TransactionEventProcessor;
import io.swagger.v3.oas.annotations.Hidden;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Internal event ingestion endpoint used when {@code outbox.transport=http}
 * (e.g. serverless PaaS deployments without a Kafka broker). Restricted to
 * {@code ROLE_SERVICE} JWTs signed with the shared internal {@code JWT_SECRET}.
 */
@Hidden
@RestController
@RequestMapping("/internal/events")
public class InternalEventController {

    private final TransactionEventProcessor processor;

    public InternalEventController(TransactionEventProcessor processor) {
        this.processor = processor;
    }

    @PostMapping("/transaction")
    public ResponseEntity<Map<String, Object>> ingestTransaction(@RequestBody TransactionEvent event) {
        boolean recorded = processor.process(event);
        return ResponseEntity.ok(Map.of(
                "transactionId", event.transactionId().toString(),
                "status", recorded ? "recorded" : "duplicate_skipped"
        ));
    }
}

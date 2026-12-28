package com.payflow.ledger.consumer;

import com.payflow.ledger.event.TransactionEvent;
import com.payflow.ledger.service.TransactionEventProcessor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Kafka listener for the {@code transactions} topic (active when
 * {@code outbox.transport=kafka}, the default).
 */
@Component
@ConditionalOnProperty(name = "outbox.transport", havingValue = "kafka", matchIfMissing = true)
public class TransactionEventListener {

    private final TransactionEventProcessor processor;

    public TransactionEventListener(TransactionEventProcessor processor) {
        this.processor = processor;
    }

    @KafkaListener(topics = "transactions", groupId = "ledger-service")
    public void onTransaction(TransactionEvent event) {
        processor.process(event);
    }
}

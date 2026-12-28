package com.payflow.transactions.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.payflow.transactions.domain.OutboxEvent;
import com.payflow.transactions.domain.OutboxStatus;
import com.payflow.transactions.event.TransactionEvent;
import com.payflow.transactions.repository.OutboxEventRepository;
import com.payflow.transactions.security.JwtUtil;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClient;

/**
 * Alternative outbox relay for deployments without a Kafka broker (active when
 * {@code outbox.transport=http}). Preserves the exact same transactional outbox,
 * {@code FOR UPDATE SKIP LOCKED} locking, ordering, retry, and cleanup guarantees,
 * delivering events to {@code ledger-service}'s internal {@code ROLE_SERVICE}-protected endpoint.
 */
@Component
@ConditionalOnProperty(name = "outbox.transport", havingValue = "http")
public class HttpOutboxPublisher {

    private static final Logger log = LoggerFactory.getLogger(HttpOutboxPublisher.class);
    private static final int BATCH_SIZE = 100;

    private final OutboxEventRepository repository;
    private final RestClient ledgerRestClient;
    private final JwtUtil jwtUtil;
    private final ObjectMapper objectMapper;
    private final long sentRetentionDays;

    public HttpOutboxPublisher(OutboxEventRepository repository,
                               @Qualifier("ledgerRestClient") RestClient ledgerRestClient,
                               JwtUtil jwtUtil,
                               ObjectMapper objectMapper,
                               @Value("${outbox.sent-retention-days:7}") long sentRetentionDays) {
        this.repository = repository;
        this.ledgerRestClient = ledgerRestClient;
        this.jwtUtil = jwtUtil;
        this.objectMapper = objectMapper;
        this.sentRetentionDays = sentRetentionDays;
    }

    @Transactional
    @Scheduled(fixedDelayString = "${outbox.poll-interval-ms:2000}")
    public void publishPending() {
        List<OutboxEvent> batch = repository.findByStatusOrderByCreatedAtAsc(
                OutboxStatus.PENDING, PageRequest.of(0, BATCH_SIZE));
        for (OutboxEvent event : batch) {
            try {
                TransactionEvent payload = objectMapper.readValue(event.getPayload(), TransactionEvent.class);
                String serviceToken = jwtUtil.generate("transactions-service", "SERVICE");
                ledgerRestClient.post()
                        .uri("/internal/events/transaction")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + serviceToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(payload)
                        .retrieve()
                        .toBodilessEntity();
            } catch (Exception e) {
                log.warn("HTTP outbox delivery failed for event {}, will retry: {}", event.getId(), e.toString());
                return; // preserve ordering
            }
            event.setStatus(OutboxStatus.SENT);
            event.setSentAt(Instant.now());
            repository.save(event);
            log.info("Delivered {} for {} via HTTP outbox", event.getEventType(), event.getAggregateId());
        }
    }

    @Transactional
    @Scheduled(fixedDelayString = "${outbox.cleanup-interval-ms:3600000}")
    public void cleanupSentEvents() {
        Instant cutoff = Instant.now().minus(Duration.ofDays(sentRetentionDays));
        int deleted = repository.deleteByStatusAndSentAtBefore(OutboxStatus.SENT, cutoff);
        if (deleted > 0) {
            log.info("Purged {} SENT outbox event(s) older than {} days", deleted, sentRetentionDays);
        }
    }
}

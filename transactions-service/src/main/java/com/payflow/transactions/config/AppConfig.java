package com.payflow.transactions.config;

import java.time.Duration;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.web.client.RestClient;

@Configuration
public class AppConfig {

    /** REST client used for the synchronous debit/credit hop to the Accounts service with explicit timeouts. */
    @Bean
    @Primary
    RestClient accountsRestClient(
            @Value("${accounts.base-url}") String baseUrl,
            @Value("${accounts.connect-timeout-ms:2000}") int connectTimeoutMs,
            @Value("${accounts.read-timeout-ms:3000}") int readTimeoutMs) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofMillis(connectTimeoutMs));
        factory.setReadTimeout(Duration.ofMillis(readTimeoutMs));
        return RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(factory)
                .build();
    }

    /** REST client used by HttpOutboxPublisher when outbox.transport=http (e.g. Render free tier). */
    @Bean("ledgerRestClient")
    RestClient ledgerRestClient(
            @Value("${ledger.base-url:http://localhost:8083}") String baseUrl,
            @Value("${ledger.connect-timeout-ms:5000}") int connectTimeoutMs,
            @Value("${ledger.read-timeout-ms:15000}") int readTimeoutMs) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofMillis(connectTimeoutMs));
        factory.setReadTimeout(Duration.ofMillis(readTimeoutMs));
        return RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(factory)
                .build();
    }

    /** Declare the topic so it exists with a known config rather than being auto-created. */
    @Bean
    @ConditionalOnProperty(name = "outbox.transport", havingValue = "kafka", matchIfMissing = true)
    NewTopic transactionsTopic() {
        return TopicBuilder.name("transactions").partitions(1).replicas(1).build();
    }
}

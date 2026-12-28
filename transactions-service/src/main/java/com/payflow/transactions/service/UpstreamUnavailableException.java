package com.payflow.transactions.service;

/** Thrown when an upstream service (accounts-service) is unreachable or its circuit breaker is open. */
public class UpstreamUnavailableException extends RuntimeException {
    public UpstreamUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}

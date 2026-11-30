package com.platform.bpm.connector;

/**
 * Represents a retryable technical failure (network timeout, HTTP 408/429/5xx)
 * eligible for Resilience4j retry and durable Deadletter persistence.
 */
public class ConnectorTechnicalException extends RuntimeException {

    private final int httpStatus;

    public ConnectorTechnicalException(int httpStatus, String message) {
        super(message);
        this.httpStatus = httpStatus;
    }

    public ConnectorTechnicalException(String message, Throwable cause) {
        super(message, cause);
        this.httpStatus = 0;
    }

    public int getHttpStatus() {
        return httpStatus;
    }
}

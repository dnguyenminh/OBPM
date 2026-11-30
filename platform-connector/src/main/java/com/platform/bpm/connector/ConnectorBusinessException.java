package com.platform.bpm.connector;

/**
 * Represents a non-retryable domain/business rejection from an external system
 * (e.g. HTTP 400/404/409/422) that should be mapped to a Flowable {@code BpmnError}.
 */
public class ConnectorBusinessException extends RuntimeException {

    private final String errorCode;
    private final int httpStatus;

    public ConnectorBusinessException(String errorCode, int httpStatus, String message) {
        super(message);
        this.errorCode = errorCode;
        this.httpStatus = httpStatus;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public int getHttpStatus() {
        return httpStatus;
    }
}

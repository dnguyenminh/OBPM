package com.platform.bpm.app.web;

import com.platform.bpm.connector.ConnectorBusinessException;
import com.platform.bpm.connector.ConnectorTechnicalException;
import com.platform.bpm.core.schema.SchemaValidationException;
import com.platform.bpm.core.security.AccessDeniedException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(SchemaValidationException.class)
    public ProblemDetail handleSchemaValidation(SchemaValidationException ex) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_CONTENT, ex.getMessage());
        pd.setTitle("Schema Validation Failed");
        pd.setProperty("className", ex.getClassName());
        pd.setProperty("schemaVersion", ex.getSchemaVersion());
        pd.setProperty("violations", ex.getViolations());
        return pd;
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ProblemDetail handleAccessDenied(AccessDeniedException ex) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(HttpStatus.FORBIDDEN, ex.getMessage());
        pd.setTitle("Access Denied");
        return pd;
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ProblemDetail handleBadRequest(IllegalArgumentException ex) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, ex.getMessage());
        pd.setTitle("Invalid Request");
        return pd;
    }

    @ExceptionHandler(ConnectorBusinessException.class)
    public ProblemDetail handleConnectorBusiness(ConnectorBusinessException ex) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_CONTENT, ex.getMessage());
        pd.setTitle("External Connector Business Rejection");
        pd.setProperty("errorCode", ex.getErrorCode());
        pd.setProperty("downstreamStatus", ex.getHttpStatus());
        return pd;
    }

    @ExceptionHandler(ConnectorTechnicalException.class)
    public ProblemDetail handleConnectorTechnical(ConnectorTechnicalException ex) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_GATEWAY, ex.getMessage());
        pd.setTitle("External Connector Technical Failure");
        return pd;
    }
}

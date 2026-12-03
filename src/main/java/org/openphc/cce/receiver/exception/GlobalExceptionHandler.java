package org.openphc.cce.receiver.exception;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.ErrorResponse;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.io.IOException;
import java.time.Instant;
import java.util.Map;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(FhirParsingException.class)
    public ResponseEntity<Map<String, Object>> handleFhirParsingException(FhirParsingException ex) {
        log.error("FHIR parsing error: {}", ex.getMessage());
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of(
                "error", "FHIR_PARSING_ERROR",
                "message", ex.getMessage(),
                "timestamp", Instant.now().toString()
        ));
    }

    @ExceptionHandler(ResourceTransformException.class)
    public ResponseEntity<Map<String, Object>> handleResourceTransformException(ResourceTransformException ex) {
        log.error("Resource transform error: {}", ex.getMessage());
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_CONTENT).body(Map.of(
                "error", "TRANSFORM_ERROR",
                "message", ex.getMessage(),
                "timestamp", Instant.now().toString()
        ));
    }

    @ExceptionHandler(OpenMrsClientException.class)
    public ResponseEntity<Map<String, Object>> handleOpenMrsClientException(OpenMrsClientException ex) {
        log.error("OpenMRS client error (HTTP {}): {}", ex.getStatusCode(), ex.getMessage());
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(Map.of(
                "error", "OPENMRS_CLIENT_ERROR",
                "message", ex.getMessage(),
                "statusCode", ex.getStatusCode(),
                "timestamp", Instant.now().toString()
        ));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, Object>> handleNotReadable(HttpMessageNotReadableException ex) {
        if (bodyWasCutOff(ex)) {
            // The connection broke or timed out while the body was read. The request itself may be
            // fine, so answer 408: the caller sends it again. A 400 would make it give up.
            log.warn("Request body not received in full: {}", ex.getMessage());
            return ResponseEntity.status(HttpStatus.REQUEST_TIMEOUT).body(Map.of(
                    "error", "REQUEST_BODY_INCOMPLETE",
                    "message", "The request body was not received in full. Send it again.",
                    "timestamp", Instant.now().toString()
            ));
        }
        log.warn("Unreadable request body: {}", ex.getMessage());
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of(
                "error", "FHIR_PARSING_ERROR",
                "message", "Request body is missing or unreadable",
                "timestamp", Instant.now().toString()
        ));
    }

    /**
     * Whether reading the body failed on the network (an {@link IOException} such as a read timeout
     * or a closed connection), not on its content.
     *
     * <p>Jackson parse errors are not network failures. This service uses Jackson 3, where they are
     * not {@code IOException}s, and a real I/O error is wrapped with its {@code IOException} as the
     * cause. In Jackson 2 they are {@code IOException}s (package {@code com.fasterxml.jackson}), so
     * they are skipped by name.
     */
    private static boolean bodyWasCutOff(HttpMessageNotReadableException ex) {
        for (Throwable cause = ex.getCause(); cause != null; cause = cause.getCause()) {
            if (cause instanceof IOException && !cause.getClass().getName().startsWith("com.fasterxml.jackson.")) {
                return true;
            }
        }
        return false;
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleGenericException(Exception ex) {
        // Spring MVC's own request errors — unknown path (404), wrong method (405), unsupported media
        // type (415), missing header… — carry their status. Answering them 500 made CCE retry requests
        // that can never succeed.
        if (ex instanceof ErrorResponse er) {
            HttpStatusCode status = er.getStatusCode();
            log.warn("Request refused ({}): {}", status.value(), ex.getMessage());
            return ResponseEntity.status(status).headers(er.getHeaders()).body(Map.of(
                    "error", "REQUEST_ERROR",
                    "message", ex.getMessage() != null ? ex.getMessage() : status.toString(),
                    "timestamp", Instant.now().toString()
            ));
        }
        log.error("Unexpected error", ex);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of(
                "error", "INTERNAL_ERROR",
                "message", "An unexpected error occurred",
                "timestamp", Instant.now().toString()
        ));
    }
}

package com.dezxxx.webhook.exception;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

@Slf4j
@RestControllerAdvice
@RequiredArgsConstructor
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

    private final ProblemBodyFactory problemBodyFactory;

    // nothing is stored: the DB transaction is rolled back, the provider sends the same webhook again
    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    public ResponseEntity<Object> handleDatabaseUnavailable(Exception ex, WebRequest request) {
        return respond(ex, ErrorCode.SERVICE_UNAVAILABLE, HttpHeaders.EMPTY, request);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Object> handleUnexpected(Exception ex, WebRequest request) {
        return respond(ex, ErrorCode.INTERNAL_ERROR, HttpHeaders.EMPTY, request);
    }

    // errors Spring MVC raises itself: every 400 is VALIDATION_ERROR, every 5xx INTERNAL_ERROR;
    // 404 of an unknown path, 405 and 415 keep their status and its name as the error
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception ex, Object body, HttpHeaders headers,
                                                             HttpStatusCode statusCode, WebRequest request) {
        if (statusCode.value() == HttpStatus.BAD_REQUEST.value()) {
            return respond(ex, ErrorCode.VALIDATION_ERROR, headers, request);
        }
        if (statusCode.is5xxServerError()) {
            return respond(ex, ErrorCode.INTERNAL_ERROR, headers, request);
        }
        HttpStatus status = HttpStatus.valueOf(statusCode.value());
        log.warn("{} -> {}: {}", path(request), status.value(), ex.getMessage());
        return ResponseEntity.status(status).headers(headers).contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problemBodyFactory.problemBody(status, status.name(), ex.getMessage(), path(request)));
    }

    private ResponseEntity<Object> respond(Exception ex, ErrorCode code, HttpHeaders headers, WebRequest request) {
        String path = path(request);
        if (code.getStatus().is5xxServerError()) {
            log.error("{} -> {} {}", path, code.getStatus().value(), code, ex);
        } else {
            log.warn("{} -> {} {}: {}", path, code.getStatus().value(), code, ex.getMessage());
        }
        return ResponseEntity.status(code.getStatus()).headers(headers).contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problemBodyFactory.problemBody(code, path));
    }

    private static String path(WebRequest request) {
        return request instanceof ServletWebRequest servlet
                ? servlet.getRequest().getRequestURI()
                : request.getDescription(false);
    }
}

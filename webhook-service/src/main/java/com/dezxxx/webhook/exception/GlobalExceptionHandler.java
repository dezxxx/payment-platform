package com.dezxxx.webhook.exception;

import com.dezxxx.provider.client.model.ErrorResponseDto;
import com.dezxxx.webhook.security.WebhookSignatureFilter;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

// the bank reads only the status: 2xx ends its retries, anything else makes it send the webhook again
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

    @ExceptionHandler(InvalidWebhookException.class)
    public ResponseEntity<ErrorResponseDto> handleInvalidWebhook(InvalidWebhookException ex, WebRequest request) {
        return respond(ex, ErrorCode.VALIDATION_ERROR, ex.getMessage(), request);
    }

    @ExceptionHandler(OutcomeNotPublishedException.class)
    public ResponseEntity<ErrorResponseDto> handleOutcomeNotPublished(OutcomeNotPublishedException ex,
                                                                      WebRequest request) {
        return respond(ex, ErrorCode.SERVICE_UNAVAILABLE, "Kafka is unavailable, send the webhook again", request);
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    public ResponseEntity<ErrorResponseDto> handleDatabaseUnavailable(Exception ex, WebRequest request) {
        return respond(ex, ErrorCode.SERVICE_UNAVAILABLE, "The database is unavailable, send the webhook again",
                request);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponseDto> handleUnexpected(Exception ex, WebRequest request) {
        return respond(ex, ErrorCode.INTERNAL_ERROR, "Unexpected error", request);
    }

    // errors Spring MVC raises itself: invalid JSON, a failed @Valid, an unknown path or method
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception ex, Object body, HttpHeaders headers,
                                                             HttpStatusCode statusCode, WebRequest request) {
        String error = statusCode.value() == HttpStatus.BAD_REQUEST.value()
                ? ErrorCode.VALIDATION_ERROR.name()
                : HttpStatus.valueOf(statusCode.value()).name();
        String message = messageOf(ex);
        log(ex, statusCode, error, message, request);
        rememberAnswerError(message, request);
        return ResponseEntity.status(statusCode).headers(headers).body(new ErrorResponseDto(error, message));
    }

    private ResponseEntity<ErrorResponseDto> respond(Exception ex, ErrorCode code, String message,
                                                     WebRequest request) {
        log(ex, code.getStatus(), code.name(), message, request);
        rememberAnswerError(message, request);
        return ResponseEntity.status(code.getStatus()).body(new ErrorResponseDto(code.name(), message));
    }

    private void log(Exception ex, HttpStatusCode status, String error, String message, WebRequest request) {
        if (status.is5xxServerError()) {
            log.error("{} -> {} {}", path(request), status.value(), error, ex);
        } else {
            log.warn("{} -> {} {}: {}", path(request), status.value(), error, message);
        }
    }

    // WebhookSignatureFilter writes it into provider_webhooks together with the status
    private static void rememberAnswerError(String message, WebRequest request) {
        request.setAttribute(WebhookSignatureFilter.ANSWER_ERROR, message, RequestAttributes.SCOPE_REQUEST);
    }

    private static String messageOf(Exception ex) {
        return switch (ex) {
            case MethodArgumentNotValidException e -> e.getBindingResult().getFieldErrors().stream()
                    .map(fieldError -> fieldError.getField() + ": " + fieldError.getDefaultMessage())
                    .sorted()
                    .collect(Collectors.joining("; "));
            case HttpMessageNotReadableException e -> "Request body is not a valid webhook";
            default -> ex.getMessage();
        };
    }

    private static String path(WebRequest request) {
        return request instanceof ServletWebRequest servlet
                ? servlet.getRequest().getRequestURI()
                : request.getDescription(false);
    }
}

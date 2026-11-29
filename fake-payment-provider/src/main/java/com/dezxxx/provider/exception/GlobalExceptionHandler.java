package com.dezxxx.provider.exception;

import com.dezxxx.provider.api.model.ErrorResponseDto;
import jakarta.validation.ConstraintViolationException;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.TypeMismatchException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;
import org.springframework.web.servlet.resource.NoResourceFoundException;

@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

    private static final String DETAILS_SEPARATOR = "; ";

    @ExceptionHandler(ProviderException.class)
    public ResponseEntity<ErrorResponseDto> handleProvider(ProviderException ex, WebRequest request) {
        return respond(ex, ex.getErrorCode(), ex.getMessage(), request);
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ErrorResponseDto> handleConstraintViolation(ConstraintViolationException ex,
                                                                      WebRequest request) {
        String message = joinSorted(ex.getConstraintViolations().stream()
                .map(violation -> lastNode(violation.getPropertyPath().toString()) + ": " + violation.getMessage()));
        return respond(ex, ErrorCode.VALIDATION_ERROR, message, request);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponseDto> handleUnexpected(Exception ex, WebRequest request) {
        ErrorCode code = ErrorCode.INTERNAL_ERROR;
        return respond(ex, code, code.getDefaultMessage(), request);
    }

    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception ex, Object body, HttpHeaders headers,
                                                             HttpStatusCode statusCode, WebRequest request) {
        ErrorCode code = codeFor(ex, statusCode);
        String error = code == null ? HttpStatus.valueOf(statusCode.value()).name() : code.name();
        String message = messageOf(ex, code);
        log(ex, statusCode, error, message, request);
        return ResponseEntity.status(statusCode).headers(headers).body(new ErrorResponseDto(error, message));
    }

    private ResponseEntity<ErrorResponseDto> respond(Exception ex, ErrorCode code, String message,
                                                     WebRequest request) {
        log(ex, code.getStatus(), code.name(), message, request);
        return ResponseEntity.status(code.getStatus()).body(new ErrorResponseDto(code.name(), message));
    }

    private void log(Exception ex, HttpStatusCode status, String error, String message, WebRequest request) {
        if (status.is5xxServerError()) {
            log.error("{} -> {} {}", path(request), status.value(), error, ex);
        } else {
            log.warn("{} -> {} {}: {}", path(request), status.value(), error, message);
        }
    }

    private ErrorCode codeFor(Exception ex, HttpStatusCode statusCode) {
        return switch (ex) {
            case NoResourceFoundException e -> ErrorCode.NOT_FOUND;
            case HttpRequestMethodNotSupportedException e -> ErrorCode.METHOD_NOT_ALLOWED;
            default -> {
                if (statusCode.value() == HttpStatus.BAD_REQUEST.value()) {
                    yield ErrorCode.VALIDATION_ERROR;
                }
                yield statusCode.is5xxServerError() ? ErrorCode.INTERNAL_ERROR : null;
            }
        };
    }

    private String messageOf(Exception ex, ErrorCode code) {
        return switch (ex) {
            case MethodArgumentNotValidException e -> joinSorted(e.getBindingResult().getFieldErrors().stream()
                    .map(error -> error.getField() + ": " + error.getDefaultMessage()));
            case HandlerMethodValidationException e -> joinSorted(e.getParameterValidationResults().stream()
                    .flatMap(result -> result.getResolvableErrors().stream()
                            .map(error -> result.getMethodParameter().getParameterName() + ": "
                                    + error.getDefaultMessage())));
            case HttpMessageNotReadableException e -> "Request body is not valid JSON";
            case TypeMismatchException e -> e.getPropertyName() + ": invalid value";
            case MissingServletRequestParameterException e -> e.getParameterName() + ": is required";
            default -> code == null ? ex.getMessage() : code.getDefaultMessage();
        };
    }

    private String joinSorted(Stream<String> details) {
        return details.sorted().collect(Collectors.joining(DETAILS_SEPARATOR));
    }

    private String lastNode(String propertyPath) {
        return propertyPath.substring(propertyPath.lastIndexOf('.') + 1);
    }

    private String path(WebRequest request) {
        return request instanceof ServletWebRequest servlet
                ? servlet.getRequest().getRequestURI()
                : request.getDescription(false);
    }
}

package com.dezxxx.payment.exception;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import jakarta.validation.ConstraintViolationException;
import java.net.URI;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.TypeMismatchException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

@Slf4j
@RestControllerAdvice
@RequiredArgsConstructor
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

    // the provider's refusal is its answer, not our failure; PaymentService logs it with the transaction_uid
    private static final Set<ErrorCode> PROVIDER_REFUSALS =
            EnumSet.of(ErrorCode.PROVIDER_REJECTED, ErrorCode.PROVIDER_UNAVAILABLE);

    private static final String PROBLEM_TYPE_BASE = "https://example.org/problems/";

    private static final String NO_TRACE = "unavailable";

    private final Tracer tracer;

    @ExceptionHandler(PaymentServiceException.class)
    public ResponseEntity<ProblemDetail> handleService(PaymentServiceException ex, WebRequest request) {
        return respond(ex, ex.getErrorCode(), ex.getMessage(), List.of(), request);
    }

    @ExceptionHandler(AuthenticationException.class)
    public ResponseEntity<ProblemDetail> handleAuthentication(AuthenticationException ex, WebRequest request) {
        ErrorCode code = ErrorCode.AUTHENTICATION_REQUIRED;
        return respond(ex, code, code.getDefaultMessage(), List.of(), request);
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ProblemDetail> handleAccessDenied(AccessDeniedException ex, WebRequest request) {
        ErrorCode code = ErrorCode.ACCESS_DENIED;
        return respond(ex, code, code.getDefaultMessage(), List.of(), request);
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ProblemDetail> handleConstraintViolation(ConstraintViolationException ex, WebRequest request) {
        List<String> details = ex.getConstraintViolations().stream()
                .map(violation -> lastNode(violation.getPropertyPath().toString()) + ": " + violation.getMessage())
                .sorted()
                .toList();
        ErrorCode code = ErrorCode.VALIDATION_ERROR;
        return respond(ex, code, code.getDefaultMessage(), details, request);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ProblemDetail> handleUnexpected(Exception ex, WebRequest request) {
        ErrorCode code = ErrorCode.INTERNAL_ERROR;
        return respond(ex, code, code.getDefaultMessage(), List.of(), request);
    }

    // the framework's own errors: every 400 is VALIDATION_ERROR, every 5xx INTERNAL_ERROR;
    // 404 of an unknown path, 405 and 415 keep their status and its name as the error
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception ex, Object body, HttpHeaders headers,
                                                             HttpStatusCode statusCode, WebRequest request) {
        ErrorCode code = codeFor(statusCode);
        if (code == null) {
            ProblemDetail problem = ProblemDetail.forStatus(statusCode);
            addPlatformFields(problem, HttpStatus.valueOf(statusCode.value()).name(), List.of());
            problem.setInstance(URI.create(path(request)));
            log.warn("{} -> {}: {}", path(request), statusCode.value(), ex.getMessage());
            return ResponseEntity.status(statusCode).headers(headers).body(problem);
        }
        return ResponseEntity.status(code.getStatus())
                .headers(headers)
                .body(problem(ex, code, code.getDefaultMessage(), detailsOf(ex), request));
    }

    private ResponseEntity<ProblemDetail> respond(Exception ex, ErrorCode code, String detail,
                                                  List<String> details, WebRequest request) {
        return ResponseEntity.status(code.getStatus()).body(problem(ex, code, detail, details, request));
    }

    private ProblemDetail problem(Exception ex, ErrorCode code, String detail,
                                  List<String> details, WebRequest request) {
        String path = path(request);
        if (code.getStatus().is5xxServerError() && !PROVIDER_REFUSALS.contains(code)) {
            log.error("{} -> {} {}", path, code.getStatus().value(), code, ex);
        } else {
            log.warn("{} -> {} {}: {}", path, code.getStatus().value(), code, detail);
        }

        ProblemDetail problem = ProblemDetail.forStatusAndDetail(code.getStatus(), detail);
        problem.setType(URI.create(PROBLEM_TYPE_BASE + code.name().toLowerCase(Locale.ROOT).replace('_', '-')));
        problem.setInstance(URI.create(path));
        addPlatformFields(problem, code.name(), details);
        return problem;
    }

    private void addPlatformFields(ProblemDetail problem, String error, List<String> details) {
        problem.setProperty("timestamp", OffsetDateTime.now(ZoneOffset.UTC));
        problem.setProperty("error", error);
        problem.setProperty("traceId", currentTraceId());
        problem.setProperty("details", details);
    }

    private ErrorCode codeFor(HttpStatusCode statusCode) {
        if (statusCode.value() == HttpStatus.BAD_REQUEST.value()) {
            return ErrorCode.VALIDATION_ERROR;
        }
        return statusCode.is5xxServerError() ? ErrorCode.INTERNAL_ERROR : null;
    }

    private List<String> detailsOf(Exception ex) {
        return switch (ex) {
            case MethodArgumentNotValidException e -> e.getBindingResult().getFieldErrors().stream()
                    .map(error -> error.getField() + ": " + error.getDefaultMessage())
                    .sorted()
                    .toList();
            case HandlerMethodValidationException e -> e.getParameterValidationResults().stream()
                    .flatMap(result -> result.getResolvableErrors().stream()
                            .map(error -> result.getMethodParameter().getParameterName() + ": " + error.getDefaultMessage()))
                    .sorted()
                    .toList();
            case TypeMismatchException e -> List.of(e.getPropertyName() + ": invalid value");
            case MissingServletRequestParameterException e -> List.of(e.getParameterName() + ": is required");
            default -> List.of();
        };
    }

    private String lastNode(String propertyPath) {
        return propertyPath.substring(propertyPath.lastIndexOf('.') + 1);
    }

    private String path(WebRequest request) {
        return request instanceof ServletWebRequest servlet
                ? servlet.getRequest().getRequestURI()
                : request.getDescription(false);
    }

    private String currentTraceId() {
        Span span = tracer.currentSpan();
        return span == null ? NO_TRACE : span.context().traceId();
    }
}

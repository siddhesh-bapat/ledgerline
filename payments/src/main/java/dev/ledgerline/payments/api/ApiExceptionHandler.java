package dev.ledgerline.payments.api;

import dev.ledgerline.payments.domain.IllegalTransitionException;
import dev.ledgerline.payments.store.DatabaseTrouble;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

@RestControllerAdvice
class ApiExceptionHandler extends ResponseEntityExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler
    ProblemDetail handle(ApiException e) {
        return Problems.of(e.status(), e.code(), e.getMessage());
    }

    @ExceptionHandler
    ProblemDetail handle(IllegalTransitionException e) {
        return Problems.of(HttpStatus.CONFLICT, "ILLEGAL_TRANSITION", e.getMessage());
    }

    /** Anything unexpected: the log gets the details, the caller gets only a request id to quote. */
    @ExceptionHandler
    ProblemDetail handle(Exception e) {
        if (DatabaseTrouble.causes(e)) {
            log.warn("Database unavailable", e);
            return Problems.of(HttpStatus.SERVICE_UNAVAILABLE, "TEMPORARILY_UNAVAILABLE",
                    "Please retry with the same Idempotency-Key");
        }
        log.error("Unhandled error", e);
        return Problems.of(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "Something went wrong on our side");
    }

    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException e, HttpHeaders headers,
                                                                  HttpStatusCode status, WebRequest request) {
        List<String> errors = e.getBindingResult().getFieldErrors().stream()
                .map(f -> f.getField() + " " + f.getDefaultMessage()).sorted().toList();
        return ResponseEntity.badRequest().body(Problems.invalid(errors));
    }

    @Override
    protected ResponseEntity<Object> handleHandlerMethodValidationException(HandlerMethodValidationException e,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        List<String> errors = e.getParameterValidationResults().stream()
                .flatMap(r -> r.getResolvableErrors().stream()
                        .map(m -> r.getMethodParameter().getParameterName() + " " + m.getDefaultMessage()))
                .sorted().toList();
        return ResponseEntity.badRequest().body(Problems.invalid(errors));
    }

    @Override
    protected ResponseEntity<Object> handleHttpMessageNotReadable(HttpMessageNotReadableException e, HttpHeaders headers,
                                                                  HttpStatusCode status, WebRequest request) {
        return ResponseEntity.badRequest().body(Problems.invalid(
                List.of("body is not valid JSON for this request; amounts must be whole numbers of cents")));
    }

    /** Every other framework error (405, 415, missing header...) in the same shape. */
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception e, Object body, HttpHeaders headers,
                                                             HttpStatusCode code, WebRequest request) {
        HttpStatus status = HttpStatus.valueOf(code.value());
        String detail = body instanceof ProblemDetail p && p.getDetail() != null && !status.is5xxServerError()
                ? p.getDetail() : status.getReasonPhrase();
        return new ResponseEntity<>(Problems.of(status, status.name(), detail), headers, status);
    }
}

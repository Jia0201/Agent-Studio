package io.agentstudio.observability.web;

import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;

/**
 * Defensive error boundary: never returns stack traces, SQL fragments, input bodies,
 * or credential echoes in HTTP error responses.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, String>> handleStatus(ResponseStatusException ex) {
        String code = ex.getReason() != null && ex.getReason().matches("^[A-Z0-9_]{2,64}$")
                ? ex.getReason()
                : "REQUEST_FAILED";
        return ResponseEntity.status(ex.getStatusCode()).body(Map.of("detail", code));
    }

    @ExceptionHandler({
        HttpMessageNotReadableException.class,
        MethodArgumentNotValidException.class,
        MethodArgumentTypeMismatchException.class,
        MissingServletRequestParameterException.class
    })
    public ResponseEntity<Map<String, String>> handleValidation(Exception ex) {
        for (Throwable cur = ex; cur != null; cur = cur.getCause()) {
            if (cur instanceof io.agentstudio.observability.security.ScopeSecurityFilter.PayloadTooLargeException) {
                return ResponseEntity.status(413)
                        .body(Map.of("detail", "REQUEST_TOO_LARGE"));
            }
        }
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).body(Map.of("detail", "INVALID_REQUEST"));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> handleBadArg(IllegalArgumentException ex) {
        String msg = ex.getMessage();
        String code = (msg != null && msg.matches("^[A-Z0-9_]{2,64}$")) ? msg : "INVALID_REQUEST";
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).body(Map.of("detail", code));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, String>> handleUnexpected(Exception ex) {
        Throwable root = ex;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        StackTraceElement top = root.getStackTrace().length > 0 ? root.getStackTrace()[0] : null;
        log.warn("Unhandled exception type={} root={} at={}",
                ex.getClass().getSimpleName(),
                root.getClass().getSimpleName(),
                top == null ? "unknown" : top.getClassName() + ":" + top.getLineNumber());
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of("detail", "INTERNAL_ERROR"));
    }
}

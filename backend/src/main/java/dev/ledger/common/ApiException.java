package dev.ledger.common;

import org.springframework.http.HttpStatus;

import java.util.List;
import java.util.Map;

/**
 * An error with a stable machine-readable {@code code}, rendered as RFC 9457 problem details.
 * Messages are written for operators: they say what was wrong and, where useful, what to do.
 */
public class ApiException extends RuntimeException {

    private final HttpStatus status;
    private final String code;
    private final transient Map<String, Object> extra;
    private final List<FieldError> fieldErrors;

    public record FieldError(String field, String message) {
    }

    public ApiException(HttpStatus status, String code, String message) {
        this(status, code, message, Map.of(), List.of());
    }

    public ApiException(HttpStatus status, String code, String message, Map<String, Object> extra,
                        List<FieldError> fieldErrors) {
        super(message);
        this.status = status;
        this.code = code;
        this.extra = extra;
        this.fieldErrors = fieldErrors;
    }

    public static ApiException badRequest(String code, String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, code, message);
    }

    public static ApiException validation(List<FieldError> errors) {
        return new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                "The request has invalid fields.", Map.of(), errors);
    }

    public static ApiException field(String field, String message) {
        return validation(List.of(new FieldError(field, message)));
    }

    public static ApiException notFound(String code, String message) {
        return new ApiException(HttpStatus.NOT_FOUND, code, message);
    }

    public static ApiException forbidden(String code, String message) {
        return new ApiException(HttpStatus.FORBIDDEN, code, message);
    }

    public static ApiException conflict(String code, String message) {
        return new ApiException(HttpStatus.CONFLICT, code, message);
    }

    public static ApiException conflict(String code, String message, Map<String, Object> extra) {
        return new ApiException(HttpStatus.CONFLICT, code, message, extra, List.of());
    }

    public static ApiException unprocessable(String code, String message) {
        return new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, code, message);
    }

    public static ApiException unavailable(String code, String message) {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, code, message);
    }

    public HttpStatus status() {
        return status;
    }

    public String code() {
        return code;
    }

    public Map<String, Object> extra() {
        return extra;
    }

    public List<FieldError> fieldErrors() {
        return fieldErrors;
    }
}

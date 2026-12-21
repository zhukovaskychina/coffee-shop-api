package shop.coffee;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import static shop.coffee.Model.ApiError;

@RestControllerAdvice
class ApiErrors {
    private static final Logger log = LoggerFactory.getLogger(ApiErrors.class);

    @ExceptionHandler
    ResponseEntity<ApiError> problem(Problem e) {
        log.info("event=request_rejected status={} code={}", e.status.value(), e.code);
        return ResponseEntity.status(e.status).body(new ApiError(e.code, e.getMessage()));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MissingRequestHeaderException.class,
            MethodArgumentTypeMismatchException.class})
    ResponseEntity<ApiError> malformed() {
        return ResponseEntity.badRequest().body(new ApiError("BAD_REQUEST", "Check request format and headers."));
    }

    @ExceptionHandler
    ResponseEntity<ApiError> invalid(MethodArgumentNotValidException e) {
        var field = e.getBindingResult().getFieldError();
        String name = field == null ? "body" : field.getField();
        int status = e.getBindingResult().getTarget() instanceof Model.Payment ? 400 : 422;
        return ResponseEntity.status(status).body(new ApiError("INVALID_INPUT", "Invalid field: " + name));
    }

    @ExceptionHandler
    ResponseEntity<ApiError> method(HttpRequestMethodNotSupportedException e) {
        return ResponseEntity.status(405).headers(e.getHeaders())
                .body(new ApiError("METHOD_NOT_ALLOWED", "Method not allowed on this endpoint."));
    }

    @ExceptionHandler
    ResponseEntity<ApiError> media(HttpMediaTypeNotSupportedException e) {
        return ResponseEntity.status(415).headers(e.getHeaders())
                .body(new ApiError("UNSUPPORTED_MEDIA_TYPE", "Send application/json."));
    }

    @ExceptionHandler(HttpMediaTypeNotAcceptableException.class)
    ResponseEntity<ApiError> accept() {
        return ResponseEntity.status(HttpStatus.NOT_ACCEPTABLE).contentType(MediaType.APPLICATION_JSON)
                .body(new ApiError("NOT_ACCEPTABLE", "Only application/json is available."));
    }

    @ExceptionHandler({TransientDataAccessException.class, CannotGetJdbcConnectionException.class,
            CannotCreateTransactionException.class})
    ResponseEntity<ApiError> unavailable(Exception e) {
        log.warn("event=database_unavailable type={}", e.getClass().getSimpleName());
        return ResponseEntity.status(503).header("Retry-After", "1")
                .body(new ApiError("DATABASE_UNAVAILABLE", "Retry later using the original idempotency key."));
    }

    @ExceptionHandler
    ResponseEntity<ApiError> database(DataAccessException e) {
        log.error("event=database_error type={}", e.getClass().getSimpleName());
        return ResponseEntity.internalServerError().body(new ApiError("DATABASE_ERROR", "Unable to complete request."));
    }

    @ExceptionHandler(NoResourceFoundException.class)
    ResponseEntity<ApiError> notFound() {
        return ResponseEntity.status(404).body(new ApiError("NOT_FOUND", "Resource not found."));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ApiError> unexpected(Exception e) {
        log.error("event=request_failed type={}", e.getClass().getSimpleName());
        return ResponseEntity.internalServerError().body(new ApiError("INTERNAL_ERROR", "Unable to complete request."));
    }
}

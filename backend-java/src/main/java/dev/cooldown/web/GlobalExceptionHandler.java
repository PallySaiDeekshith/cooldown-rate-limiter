package dev.cooldown.web;

import dev.cooldown.engine.RateLimitConfigException;
import dev.cooldown.model.ApiModels.ApiErrorDetail;
import dev.cooldown.model.ApiModels.ApiErrorResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(RateLimitConfigException.class)
    public ResponseEntity<ApiErrorResponse> handleConfig(RateLimitConfigException ex) {
        return ResponseEntity.badRequest().body(
                new ApiErrorResponse(new ApiErrorDetail("INVALID_CONFIG", ex.getMessage(), null))
        );
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiErrorResponse> handleMalformedJson(HttpMessageNotReadableException ex) {
        return ResponseEntity.badRequest().body(
                new ApiErrorResponse(new ApiErrorDetail("INVALID_JSON", "Malformed JSON request body.", null))
        );
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiErrorResponse> handleUnexpected(Exception ex) {
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(
                new ApiErrorResponse(new ApiErrorDetail("INTERNAL_ERROR", ex.getMessage(), null))
        );
    }
}

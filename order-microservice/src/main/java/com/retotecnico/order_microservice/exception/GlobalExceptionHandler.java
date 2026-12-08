package com.retotecnico.order_microservice.exception;

import com.retotecnico.order_microservice.dto.ErrorResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.time.LocalDateTime;
import java.util.concurrent.TimeoutException;

@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(OrderNotFoundException.class)
    public Mono<ResponseEntity<ErrorResponse>> handleNotFound(OrderNotFoundException ex, ServerWebExchange exchange) {
        return build(HttpStatus.NOT_FOUND, ex, exchange);
    }

    @ExceptionHandler({OrderCannotBeCancelledException.class, InsufficientStockException.class})
    public Mono<ResponseEntity<ErrorResponse>> handleConflict(RuntimeException ex, ServerWebExchange exchange) {
        return build(HttpStatus.CONFLICT, ex, exchange);
    }

    @ExceptionHandler(ProductNotAvailableException.class)
    public Mono<ResponseEntity<ErrorResponse>> handleProductNotAvailable(ProductNotAvailableException ex, ServerWebExchange exchange) {
        return build(HttpStatus.UNPROCESSABLE_CONTENT, ex, exchange);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public Mono<ResponseEntity<ErrorResponse>> handleBadRequest(IllegalArgumentException ex, ServerWebExchange exchange) {
        return build(HttpStatus.BAD_REQUEST, ex, exchange);
    }

    @ExceptionHandler(TimeoutException.class)
    public Mono<ResponseEntity<ErrorResponse>> handleTimeout(TimeoutException ex, ServerWebExchange exchange) {
        return build(HttpStatus.SERVICE_UNAVAILABLE, ex, exchange);
    }

    @ExceptionHandler(Exception.class)
    public Mono<ResponseEntity<ErrorResponse>> handleGenericError(Exception ex, ServerWebExchange exchange) {
        return build(HttpStatus.INTERNAL_SERVER_ERROR, ex, exchange);
    }

    private Mono<ResponseEntity<ErrorResponse>> build(HttpStatus status, Exception ex, ServerWebExchange exchange) {
        String traceId = exchange.getResponse().getHeaders().getFirst("X-Trace-Id");
        ErrorResponse error = new ErrorResponse(LocalDateTime.now(), status.value(), ex.getMessage(), traceId);
        return Mono.just(ResponseEntity.status(status).body(error));
    }
}

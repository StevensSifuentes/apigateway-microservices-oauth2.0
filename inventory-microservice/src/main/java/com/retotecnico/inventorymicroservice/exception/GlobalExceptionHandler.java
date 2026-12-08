package com.retotecnico.inventorymicroservice.exception;

import com.retotecnico.inventorymicroservice.dto.ErrorResponse;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.time.LocalDateTime;

@RestControllerAdvice
public class GlobalExceptionHandler
{
    @ExceptionHandler(ProductNotFoundException.class)
    public Mono<ResponseEntity<ErrorResponse>> handleProductNotFound(ProductNotFoundException ex, ServerWebExchange exchange)
    {
        return build(HttpStatus.NOT_FOUND, ex, exchange);
    }

    @ExceptionHandler(InsufficientStockException.class)
    public Mono<ResponseEntity<ErrorResponse>> handleInsufficientStock(InsufficientStockException ex, ServerWebExchange exchange)
    {
        return build(HttpStatus.CONFLICT, ex, exchange);
    }

    @ExceptionHandler(OptimisticLockingFailureException.class)
    public Mono<ResponseEntity<ErrorResponse>> handleOptimisticLock(OptimisticLockingFailureException ex, ServerWebExchange exchange)
    {
        return build(HttpStatus.CONFLICT, ex, exchange);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public Mono<ResponseEntity<ErrorResponse>> handleBadRequest(IllegalArgumentException ex, ServerWebExchange exchange)
    {
        return build(HttpStatus.BAD_REQUEST, ex, exchange);
    }

    @ExceptionHandler(Exception.class)
    public Mono<ResponseEntity<ErrorResponse>> handleGenericError(Exception ex, ServerWebExchange exchange)
    {
        return build(HttpStatus.INTERNAL_SERVER_ERROR, ex, exchange);
    }

    private Mono<ResponseEntity<ErrorResponse>> build(HttpStatus status, Exception ex, ServerWebExchange exchange)
    {
        String traceId = exchange.getResponse().getHeaders().getFirst("X-Trace-Id");
        ErrorResponse error = new ErrorResponse(LocalDateTime.now(), status.value(), ex.getMessage(), traceId);
        return Mono.just(ResponseEntity.status(status).body(error));
    }
}

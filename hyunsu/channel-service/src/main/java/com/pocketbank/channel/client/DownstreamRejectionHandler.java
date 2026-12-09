package com.pocketbank.channel.client;

import com.pocketbank.shared.ApiResponse;
import com.pocketbank.shared.ErrorCode;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

// 서킷이 열렸거나 동시 호출 상한이 차서 내부 서비스에 보내지 않은 요청(SERVICE_BUSY)
// Retry-After(초): 서킷은 열린 상태 대기 시간 전체(남은 시간이 아니라 상한), 상한은 1초
// 예상한 보호 동작이라 건마다 알리지 않는다(서킷이 열릴 때 한 번 알린다: DownstreamClients). 몰리면 초당 수백 건이라 DEBUG 다
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
class DownstreamRejectionHandler {

    private static final Logger log = LoggerFactory.getLogger(DownstreamRejectionHandler.class);

    private final CircuitBreakerRegistry circuitBreakers;

    DownstreamRejectionHandler(CircuitBreakerRegistry circuitBreakers) {
        this.circuitBreakers = circuitBreakers;
    }

    @ExceptionHandler(CallNotPermittedException.class)
    ResponseEntity<ApiResponse<Void>> handleCircuitOpen(CallNotPermittedException e) {
        long waitMillis = circuitBreakers
                .circuitBreaker(e.getCausingCircuitBreakerName())
                .getCircuitBreakerConfig()
                .getWaitIntervalFunctionInOpenState()
                .apply(1);
        return notSent(e, Duration.ofMillis(waitMillis));
    }

    @ExceptionHandler(BulkheadFullException.class)
    ResponseEntity<ApiResponse<Void>> handleBulkheadFull(BulkheadFullException e) {
        return notSent(e, Duration.ofSeconds(1));
    }

    private static ResponseEntity<ApiResponse<Void>> notSent(RuntimeException e, Duration retryAfter) {
        log.debug("downstream call not sent: {}", e.getMessage());
        long seconds = Math.max(1, (retryAfter.toMillis() + 999) / 1000);
        return ResponseEntity.status(ErrorCode.SERVICE_BUSY.status())
                .contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(seconds))
                .body(ApiResponse.failure(ErrorCode.SERVICE_BUSY));
    }
}

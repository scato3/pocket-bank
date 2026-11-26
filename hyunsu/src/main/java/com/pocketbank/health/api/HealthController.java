package com.pocketbank.health.api;

import com.pocketbank.shared.ApiResponse;
import java.time.Clock;
import java.time.Instant;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class HealthController {

    private final Clock clock;

    HealthController(Clock clock) {
        this.clock = clock;
    }

    @GetMapping("/api/health")
    ApiResponse<HealthResponse> health() {
        // Instant 는 JSON 에 "...Z"(UTC)로 나간다. LocalDateTime 은 오프셋이 없어 시간대를 알 수 없다
        return ApiResponse.success(new HealthResponse("UP", Instant.now(clock)));
    }

    record HealthResponse(String status, Instant checkedAt) {}
}

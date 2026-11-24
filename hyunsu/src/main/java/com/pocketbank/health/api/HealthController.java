package com.pocketbank.health.api;

import java.time.Clock;
import java.time.Instant;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

// 서버가 살아 있는지 확인하는 API. 로드밸런서·모니터링이 주기적으로 호출한다
@RestController // 반환값을 JSON 으로 바꿔 응답 본문에 쓴다
class HealthController { // public 이 아니다: 다른 패키지에서 직접 쓸 일이 없는 클래스는 감춘다 (스킬 규칙)

    // 현재 시각은 주입받은 Clock 으로 얻는다 (java-clock-inject 규칙)
    // Instant.now() 를 직접 부르면 테스트에서 시각을 고정할 수 없고, 계정계 서비스와 시각을 얻는 방식이 달라진다
    private final Clock clock;

    // 생성자 주입: 생성자가 하나라 스프링이 자동으로 Clock 빈(shared.ClockConfig)을 넣어 준다
    HealthController(Clock clock) {
        this.clock = clock;
    }

    @GetMapping("/api/health") // GET /api/health 요청을 이 메서드가 받는다
    HealthResponse health() {
        // Instant: 시간대 없는 UTC 시각. JSON 으로 "2026-11-17T01:00:00Z" 처럼 Z(=UTC 오프셋)가 붙어 나간다.
        // LocalDateTime 을 쓰면 오프셋 없이 나가서, 클라이언트가 KST 인지 UTC 인지 알 수 없다
        return new HealthResponse("UP", Instant.now(clock));
    }

    // 응답 DTO. record: 필드·생성자·getter·equals 를 자동으로 만든 불변 객체
    // 엔티티를 그대로 응답하지 않고 항상 응답 전용 타입을 둔다 (은행 규칙)
    record HealthResponse(String status, Instant checkedAt) {}
}

package com.pocketbank.transfer;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

// minAge: 요청한 지 이만큼 지난 송금만 조회한다. 응답을 기다리는 중인 요청과 겹치지 않게 한다
// notFoundFinalAfter: 상대 은행 처리 마감(요청 시각 + 10분) + 시계 차이 여유. 이 뒤의 "요청 없음"만 실패로 확정한다
// manualReviewAfter: 이 시간이 지나도 결과를 모르면 사람이 확인한다(보류 유지)
// 함정: 인스턴스가 여럿이면 requestedAt 과 지금을 다른 서버 시계로 읽는다. 시계 차이 여유가 서버 간 차이까지 덮어야 한다
@ConfigurationProperties(prefix = "pocketbank.interbank-recovery")
record InterbankRecoveryProperties(Duration minAge, Duration notFoundFinalAfter, Duration manualReviewAfter) {

    // 상대 은행 처리 마감. 이보다 짧게 잡으면 상대가 아직 처리할 수 있는 송금을 실패로 닫아 돈이 두 번 나간다
    static final Duration BANK_PROCESSING_CUTOFF = Duration.ofMinutes(10);

    // 잘못된 값은 첫 조회가 아니라 앱 시작 때 실패한다
    InterbankRecoveryProperties {
        if (minAge == null || notFoundFinalAfter == null || manualReviewAfter == null) {
            throw new IllegalArgumentException("pocketbank.interbank-recovery.* must be set");
        }
        if (notFoundFinalAfter.compareTo(BANK_PROCESSING_CUTOFF) <= 0) {
            throw new IllegalArgumentException("not-found-final-after must be longer than the bank cutoff (10m)");
        }
        if (manualReviewAfter.compareTo(notFoundFinalAfter) <= 0) {
            throw new IllegalArgumentException("manual-review-after must be longer than not-found-final-after");
        }
    }
}

package com.pocketbank.account.domain;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

// 대사 상한. 키가 빠지거나 잠금 시간 이상이면 앱 시작 때 실패한다
// 함정: 상한이 잠금(lockAtMostFor)보다 길면 대사가 도는 중에 잠금이 풀려 다른 인스턴스가 같은 대사를 겹쳐 돌린다
@ConfigurationProperties(prefix = "pocketbank.reconciliation")
record ReconciliationProperties(Duration timeout, Duration fullTimeout) {

    ReconciliationProperties {
        requireShorterThan("timeout", timeout, ReconciliationJob.LOCK);
        requireShorterThan("full-timeout", fullTimeout, ReconciliationJob.FULL_LOCK);
    }

    private static void requireShorterThan(String key, Duration value, String lock) {
        if (value == null || value.isNegative() || value.isZero() || value.compareTo(Duration.parse(lock)) >= 0) {
            throw new IllegalArgumentException(
                    "pocketbank.reconciliation." + key + " must be positive and shorter than the lock " + lock);
        }
    }
}

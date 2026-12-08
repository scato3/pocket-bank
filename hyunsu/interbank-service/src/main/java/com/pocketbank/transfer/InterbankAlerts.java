package com.pocketbank.transfer;

import com.pocketbank.shared.ErrorReporter;
import io.sentry.SentryLevel;
import java.util.Map;
import org.springframework.stereotype.Component;

// 타행 송금 업무 알림. 어느 송금인지는 로그에 요청 번호로 남긴다
@Component
class InterbankAlerts {

    private final ErrorReporter errorReporter;

    InterbankAlerts(ErrorReporter errorReporter) {
        this.errorReporter = errorReporter;
    }

    // 돈은 보류돼 있고 조회로 닫아야 한다
    void reportOutcomeUnknown() {
        errorReporter.reportAlert(
                "interbank transfer outcome unknown", SentryLevel.WARNING, "interbank-outcome-unknown", Map.of());
    }

    void reportManualReview() {
        errorReporter.reportAlert(
                "interbank transfer needs manual review", SentryLevel.ERROR, "interbank-manual-review", Map.of());
    }

    // 송금 건은 닫혔거나 없는데 계정계 보류는 묶여 있다
    void reportHoldMismatch(int count) {
        errorReporter.reportAlert(
                "interbank hold mismatch",
                SentryLevel.ERROR,
                "interbank-hold-mismatch",
                Map.of("mismatchCount", String.valueOf(count)));
    }
}

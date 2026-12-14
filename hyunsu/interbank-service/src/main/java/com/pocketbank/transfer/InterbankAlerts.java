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

    // 정산 파일과 우리 송금 건이 다르다. 어느 건인지는 settlement_mismatches 에 있다
    void reportSettlementMismatch(int count) {
        errorReporter.reportAlert(
                "settlement mismatch",
                SentryLevel.ERROR,
                "settlement-mismatch",
                Map.of("mismatchCount", String.valueOf(count)));
    }

    // 다시 받은 정산 파일이 처음 검사한 파일과 다르다. 이어 싣지 않고 멈춘다. 사람이 상대 은행에 확인해야 풀린다
    void reportSettlementFileChanged() {
        errorReporter.reportAlert("settlement file changed", SentryLevel.ERROR, "settlement-file-changed", Map.of());
    }

    // 상대 은행이 그 정산일 기록을 잃어 대사할 수 없다. 다시 받지 않는다. 사람이 상대 은행과 따로 맞춰야 한다
    void reportSettlementRecordsLost() {
        errorReporter.reportAlert("settlement records lost", SentryLevel.ERROR, "settlement-records-lost", Map.of());
    }

    // 정산 파일을 받지 못했거나 깨졌거나 대사 작업이 실패했다. 다음 회차가 같은 정산일을 다시 돌린다
    void reportSettlementFailed() {
        errorReporter.reportAlert(
                "settlement reconciliation failed", SentryLevel.WARNING, "settlement-failed", Map.of());
    }
}

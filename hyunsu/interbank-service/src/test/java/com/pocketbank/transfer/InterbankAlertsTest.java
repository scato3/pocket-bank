package com.pocketbank.transfer;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.pocketbank.shared.ErrorReporter;
import io.sentry.SentryLevel;
import java.util.Map;
import org.junit.jupiter.api.Test;

// 알림 수준과 fingerprint 는 Sentry 알림 규칙·이슈 묶음이 기대는 값이다. 바뀌면 운영 알림이 조용히 끊긴다
class InterbankAlertsTest {

    final ErrorReporter reporter = mock(ErrorReporter.class);
    final InterbankAlerts alerts = new InterbankAlerts(reporter);

    @Test
    void 결과_모름은_WARNING으로_보낸다() {
        alerts.reportOutcomeUnknown();

        verify(reporter)
                .reportAlert(
                        "interbank transfer outcome unknown",
                        SentryLevel.WARNING,
                        "interbank-outcome-unknown",
                        Map.of());
    }

    @Test
    void 수동_확인은_ERROR로_보낸다() {
        alerts.reportManualReview();

        verify(reporter)
                .reportAlert(
                        "interbank transfer needs manual review",
                        SentryLevel.ERROR,
                        "interbank-manual-review",
                        Map.of());
    }

    @Test
    void 송금_건과_보류의_교차_대사_불일치는_건수만_ERROR로_보낸다() {
        alerts.reportHoldMismatch(4);

        verify(reporter)
                .reportAlert(
                        "interbank hold mismatch",
                        SentryLevel.ERROR,
                        "interbank-hold-mismatch",
                        Map.of("mismatchCount", "4"));
    }

    @Test
    void 정산_대사_불일치는_건수만_ERROR로_보낸다() {
        alerts.reportSettlementMismatch(3);

        verify(reporter)
                .reportAlert(
                        "settlement mismatch", SentryLevel.ERROR, "settlement-mismatch", Map.of("mismatchCount", "3"));
    }

    @Test
    void 정산_파일이_바뀐_것은_ERROR로_보낸다() {
        alerts.reportSettlementFileChanged();

        verify(reporter).reportAlert("settlement file changed", SentryLevel.ERROR, "settlement-file-changed", Map.of());
    }

    @Test
    void 상대_은행이_정산_기록을_잃은_날은_ERROR로_보낸다() {
        alerts.reportSettlementRecordsLost();

        verify(reporter).reportAlert("settlement records lost", SentryLevel.ERROR, "settlement-records-lost", Map.of());
    }

    @Test
    void 정산_대사_작업_실패는_WARNING으로_보낸다() {
        alerts.reportSettlementFailed();

        verify(reporter)
                .reportAlert("settlement reconciliation failed", SentryLevel.WARNING, "settlement-failed", Map.of());
    }
}

package com.pocketbank.account.domain;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.pocketbank.shared.ErrorReporter;
import io.sentry.SentryLevel;
import java.time.LocalDate;
import java.util.Map;
import org.junit.jupiter.api.Test;

// 알림 수준과 fingerprint 는 Sentry 알림 규칙·이슈 묶음이 기대는 값이다. 바뀌면 운영 알림이 조용히 끊긴다
class AccountAlertsTest {

    final ErrorReporter reporter = mock(ErrorReporter.class);
    final AccountAlerts alerts = new AccountAlerts(reporter);

    @Test
    void 원장_대사_불일치는_건수만_ERROR로_보낸다() {
        alerts.reportLedgerMismatch(3);

        verify(reporter)
                .reportAlert(
                        "ledger balance mismatch",
                        SentryLevel.ERROR,
                        "ledger-balance-mismatch",
                        Map.of("mismatchCount", "3"));
    }

    @Test
    void 보류_대사_불일치는_건수만_ERROR로_보낸다() {
        alerts.reportHoldMismatch(2);

        verify(reporter)
                .reportAlert(
                        "hold amount mismatch",
                        SentryLevel.ERROR,
                        "hold-amount-mismatch",
                        Map.of("mismatchCount", "2"));
    }

    @Test
    void 불균형_전표는_건수만_ERROR로_보낸다() {
        alerts.reportUnbalancedJournalEntries(2);

        verify(reporter)
                .reportAlert(
                        "journal entries unbalanced",
                        SentryLevel.ERROR,
                        "journal-entry-unbalanced",
                        Map.of("unbalancedCount", "2"));
    }

    @Test
    void 마감_막힘은_날짜와_건수를_ERROR로_보낸다() {
        alerts.reportClosingBlocked(LocalDate.of(2026, 12, 4), 2);

        verify(reporter)
                .reportAlert(
                        "daily closing blocked",
                        SentryLevel.ERROR,
                        "daily-closing-blocked",
                        Map.of("businessDate", "2026-12-04", "unbalancedCount", "2"));
    }

    @Test
    void 내년_휴일_누락은_WARNING으로_보낸다() {
        alerts.reportMissingHolidays(2028);

        verify(reporter)
                .reportAlert(
                        "holidays missing for next year",
                        SentryLevel.WARNING,
                        "holidays-missing",
                        Map.of("holidayYear", "2028"));
    }

    @Test
    void 다시_보낸_거래_이벤트는_건수를_WARNING으로_보낸다() {
        alerts.reportTransactionEventsRepublished(3);

        verify(reporter)
                .reportAlert(
                        "transaction events republished",
                        SentryLevel.WARNING,
                        "transaction-events-republished",
                        Map.of("republishedCount", "3"));
    }

    @Test
    void 계좌_락을_못_쓰면_원인_종류만_WARNING으로_보낸다() {
        alerts.reportAccountLockUnavailable("RedisConnectionException");

        verify(reporter)
                .reportAlert(
                        "account lock unavailable",
                        SentryLevel.WARNING,
                        "account-lock-unavailable",
                        Map.of("cause", "RedisConnectionException"));
    }
}

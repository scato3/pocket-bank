package com.pocketbank.account.domain;

import com.pocketbank.shared.ErrorReporter;
import io.sentry.SentryLevel;
import java.time.LocalDate;
import java.util.Map;
import org.springframework.stereotype.Component;

// 계정계 업무 알림(대사·마감). 건수만 보내고 어느 계좌·전표인지는 로그에 내부 id 로 남긴다
@Component
class AccountAlerts {

    private final ErrorReporter errorReporter;

    AccountAlerts(ErrorReporter errorReporter) {
        this.errorReporter = errorReporter;
    }

    void reportLedgerMismatch(int count) {
        errorReporter.reportAlert(
                "ledger balance mismatch",
                SentryLevel.ERROR,
                "ledger-balance-mismatch",
                Map.of("mismatchCount", String.valueOf(count)));
    }

    // 계좌의 보류 금액이 묶인 보류 합계와 다르다
    void reportHoldMismatch(int count) {
        errorReporter.reportAlert(
                "hold amount mismatch",
                SentryLevel.ERROR,
                "hold-amount-mismatch",
                Map.of("mismatchCount", String.valueOf(count)));
    }

    void reportUnbalancedJournalEntries(int count) {
        errorReporter.reportAlert(
                "journal entries unbalanced",
                SentryLevel.ERROR,
                "journal-entry-unbalanced",
                Map.of("unbalancedCount", String.valueOf(count)));
    }

    // 차대가 안 맞는 전표 때문에 그날부터 마감하지 못했다
    void reportClosingBlocked(LocalDate businessDate, int unbalancedCount) {
        errorReporter.reportAlert(
                "daily closing blocked",
                SentryLevel.ERROR,
                "daily-closing-blocked",
                Map.of("businessDate", businessDate.toString(), "unbalancedCount", String.valueOf(unbalancedCount)));
    }

    // 다음 해 휴일 마이그레이션 누락. 돈이 틀어지진 않지만 휴일 거래의 회계일이 어긋나 WARNING 으로 보낸다
    void reportMissingHolidays(int year) {
        errorReporter.reportAlert(
                "holidays missing for next year",
                SentryLevel.WARNING,
                "holidays-missing",
                Map.of("holidayYear", String.valueOf(year)));
    }

    // 알림 서비스가 받지 못한 거래를 다시 보냈다. 원인은 발행 실패(브로커 장애·앱 종료)이거나 알림 소비 지연이다
    void reportTransactionEventsRepublished(int count) {
        errorReporter.reportAlert(
                "transaction events republished",
                SentryLevel.WARNING,
                "transaction-events-republished",
                Map.of("republishedCount", String.valueOf(count)));
    }

    // 계좌 Redis 락(AccountLocks)을 못 써 DB 락만으로 거래하고 있다
    void reportAccountLockUnavailable(String cause) {
        errorReporter.reportAlert(
                "account lock unavailable", SentryLevel.WARNING, "account-lock-unavailable", Map.of("cause", cause));
    }
}

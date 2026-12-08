package com.pocketbank.shared;

import io.sentry.IScopes;
import io.sentry.ScopesAdapter;
import io.sentry.SentryLevel;
import java.time.LocalDate;
import java.util.List;
import org.springframework.stereotype.Component;

// 오류 추적 서비스(Sentry)로 보내는 창구
@Component
public class ErrorReporter {

    static final String TRACE_ID_TAG = "traceId";

    private final IScopes scopes;

    // 자동 설정의 IScopes 빈도 같은 ScopesAdapter 다. 직접 쓰면 슬라이스 테스트(@WebMvcTest)에서도 빈을 만든다
    public ErrorReporter() {
        this(ScopesAdapter.getInstance());
    }

    ErrorReporter(IScopes scopes) {
        this.scopes = scopes;
    }

    // traceId 는 응답에 실은 값을 그대로 받는다. MDC 에서 다시 읽으면 응답과 태그가 어긋날 수 있다
    public void reportHttpUnexpected(Throwable error, String traceId) {
        scopes.captureException(error, scope -> scope.setTag(TRACE_ID_TAG, traceId));
    }

    // 요청 밖(예약 작업 등)
    public void reportUnexpected(Throwable error) {
        scopes.captureException(error);
    }

    // 건수만 보낸다(어느 계좌인지는 로그에 내부 id 로). fingerprint 를 고정해 날마다 같은 이슈에 쌓는다
    public void reportLedgerMismatch(int count) {
        scopes.captureMessage("ledger balance mismatch", SentryLevel.ERROR, scope -> {
            scope.setTag("mismatchCount", String.valueOf(count));
            scope.setFingerprint(List.of("ledger-balance-mismatch"));
        });
    }

    // 계좌의 보류 금액이 결과를 기다리는 송금 합계와 다르다. 어느 계좌인지는 로그에 내부 id 로 남긴다
    public void reportHoldMismatch(int count) {
        scopes.captureMessage("hold amount mismatch", SentryLevel.ERROR, scope -> {
            scope.setTag("mismatchCount", String.valueOf(count));
            scope.setFingerprint(List.of("hold-amount-mismatch"));
        });
    }

    // 어느 전표인지는 로그에 전표 id 로 남긴다
    public void reportUnbalancedJournalEntries(int count) {
        scopes.captureMessage("journal entries unbalanced", SentryLevel.ERROR, scope -> {
            scope.setTag("unbalancedCount", String.valueOf(count));
            scope.setFingerprint(List.of("journal-entry-unbalanced"));
        });
    }

    // 차대가 안 맞는 전표 때문에 그날부터 마감하지 못했다. 어느 전표인지는 로그에 전표 id 로 남긴다
    public void reportClosingBlocked(LocalDate businessDate, int unbalancedCount) {
        scopes.captureMessage("daily closing blocked", SentryLevel.ERROR, scope -> {
            scope.setTag("businessDate", businessDate.toString());
            scope.setTag("unbalancedCount", String.valueOf(unbalancedCount));
            scope.setFingerprint(List.of("daily-closing-blocked"));
        });
    }

    // 타행 송금 결과 모름. 돈은 보류돼 있고 조회로 닫아야 한다. 어느 송금인지는 로그에 요청 번호로 남는다
    public void reportInterbankOutcomeUnknown() {
        scopes.captureMessage("interbank transfer outcome unknown", SentryLevel.WARNING, scope -> {
            scope.setFingerprint(List.of("interbank-outcome-unknown"));
        });
    }

    // 어느 송금인지는 로그에 요청 번호로 남는다
    public void reportInterbankManualReview() {
        scopes.captureMessage("interbank transfer needs manual review", SentryLevel.ERROR, scope -> {
            scope.setFingerprint(List.of("interbank-manual-review"));
        });
    }

    // 다음 해 휴일 마이그레이션 누락. 돈이 틀어지진 않지만 휴일 거래의 회계일이 어긋나 WARNING 으로 보낸다
    public void reportMissingHolidays(int year) {
        scopes.captureMessage("holidays missing for next year", SentryLevel.WARNING, scope -> {
            scope.setTag("holidayYear", String.valueOf(year));
            scope.setFingerprint(List.of("holidays-missing"));
        });
    }
}

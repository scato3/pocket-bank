package com.pocketbank.account.domain;

import java.time.LocalDate;
import java.util.List;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

// 밀린 날을 날짜 순서대로 하루씩 마감한다. 차대가 안 맞는 날에서 멈춘다. 그 뒤 날은 전일 잔액(그날 마감)이 없다
// 영업일 전환 작업과 같은 잠금 이름이다. 전환 작업 안에서 부르면 이미 잡은 잠금으로 그대로 돌고, 앱 시작 때 따로 부르면 잠근다
// 함정: 인스턴스 둘이 같은 날을 마감하면 늦은 쪽이 마감 PK 위반으로 실패해 거짓 오류가 난다
// 앱 시작 마감은 끝나면 바로 푼다(lockAtLeastFor 0). 남겨 두면 자정 직전 재시작 때 자정 전환 실행이 모든 인스턴스에서 건너뛴다
@Component
class PendingDaysCloser {

    static final String LOCK = "business-day-switch";

    private static final Logger log = LoggerFactory.getLogger(PendingDaysCloser.class);

    private final DailyClosing dailyClosing;
    private final TrialBalance trialBalance;
    private final AccountAlerts alerts;

    PendingDaysCloser(DailyClosing dailyClosing, TrialBalance trialBalance, AccountAlerts alerts) {
        this.dailyClosing = dailyClosing;
        this.trialBalance = trialBalance;
        this.alerts = alerts;
    }

    @SchedulerLock(name = LOCK, lockAtMostFor = "PT9M", lockAtLeastFor = "PT0S")
    void close(boolean alertIfBlocked) {
        for (LocalDate date : dailyClosing.findDatesToClose()) {
            List<Long> entryIds = trialBalance.findUnbalancedEntryIds(date);
            if (!entryIds.isEmpty()) {
                if (!alertIfBlocked) {
                    log.debug("daily closing still blocked businessDate={}", date);
                    return;
                }
                log.error(
                        "daily closing blocked businessDate={} unbalancedEntryCount={} entryIds={}",
                        date,
                        entryIds.size(),
                        entryIds);
                alerts.reportClosingBlocked(date, entryIds.size());
                return;
            }
            dailyClosing.close(date);
            log.info("daily closed businessDate={}", date);
        }
    }
}

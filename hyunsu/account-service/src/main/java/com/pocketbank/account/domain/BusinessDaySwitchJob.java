package com.pocketbank.account.domain;

import com.pocketbank.shared.ErrorReporter;
import java.time.Clock;
import java.time.LocalDate;
import java.time.Month;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

// 영업일 전환: 오늘(KST) 이후 첫 영업일로 현재 영업일을 옮기고, 넘어갔으면 지난 영업일을 마감한다
// 휴일 자정에는 다음 영업일로 넘어간다
// 함정: 전환과 마감은 각자 트랜잭션이다. 전환이 커밋돼야 지난 날 전표를 쓰던 거래가 모두 끝나 마감이 그날을 다 본다
@Component
class BusinessDaySwitchJob {

    private static final Logger log = LoggerFactory.getLogger(BusinessDaySwitchJob.class);

    private final BusinessCalendar businessCalendar;
    private final DailyClosing dailyClosing;
    private final TrialBalance trialBalance;
    private final ErrorReporter errorReporter;
    private final AccountAlerts alerts;
    private final Clock clock;

    BusinessDaySwitchJob(
            BusinessCalendar businessCalendar,
            DailyClosing dailyClosing,
            TrialBalance trialBalance,
            ErrorReporter errorReporter,
            AccountAlerts alerts,
            Clock clock) {
        this.businessCalendar = businessCalendar;
        this.dailyClosing = dailyClosing;
        this.trialBalance = trialBalance;
        this.errorReporter = errorReporter;
        this.alerts = alerts;
        this.clock = clock;
    }

    // 마감은 매번 시도해 일시 오류나 고친 불일치를 10분 안에 따라잡는다. 막힌 날 알림은 넘어간 실행에서만 보낸다
    @Scheduled(cron = "${pocketbank.business-day.switch-cron}", zone = "Asia/Seoul")
    void switchBusinessDay() {
        boolean switched = switchToToday();
        closePendingDays(switched);
    }

    // 자정에 앱이 내려가 있었으면 전날 영업일에 머물러 그 사이 거래가 전날 장부에 들어간다. 마감도 밀려 있을 수 있다
    // 전환이 실패하면 앱이 뜨지 않는다. 영업일이 틀린 채 거래를 받는 것보다 낫다
    // 마감이 실패해도 앱은 뜬다. 영업일은 이미 맞고, 사후 집계 때문에 거래를 멈추지 않는다. 10분 뒤 다시 시도한다
    @EventListener(ApplicationReadyEvent.class)
    void switchAndCatchUpOnStartup() {
        switchToToday();
        try {
            closePendingDays(true);
        } catch (RuntimeException e) {
            log.error("daily closing failed on startup", e);
            errorReporter.reportUnexpected(e);
        }
    }

    private boolean switchToToday() {
        LocalDate today = LocalDate.ofInstant(clock.instant(), BusinessCalendar.BANK_ZONE);
        LocalDate target = businessCalendar.firstBusinessDayOnOrAfter(today);
        if (!businessCalendar.advanceTo(target)) {
            log.debug("business day unchanged (target {})", target);
            return false;
        }
        log.info("business day switched to {}", target);
        warnIfNextYearHolidaysMissing(today);
        return true;
    }

    // 날짜 순서대로 하루씩 마감한다. 차대가 안 맞는 날에서 멈춘다. 그 뒤 날은 전일 잔액(그날 마감)이 없다
    private void closePendingDays(boolean alertIfBlocked) {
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

    // 영업일이 바뀔 때만 본다. 10분마다 보면 12월 내내 하루 144번 경고한다
    private void warnIfNextYearHolidaysMissing(LocalDate today) {
        int nextYear = today.getYear() + 1;
        if (today.getMonth() == Month.DECEMBER && !businessCalendar.hasHolidaysIn(nextYear)) {
            log.warn("holidays missing for next year nextYear={}", nextYear);
            alerts.reportMissingHolidays(nextYear);
        }
    }
}

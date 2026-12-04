package com.pocketbank.account.domain;

import com.pocketbank.shared.ErrorReporter;
import java.time.Clock;
import java.time.LocalDate;
import java.time.Month;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

// 영업일 전환: 오늘(KST) 이후 첫 영업일로 현재 영업일을 옮긴다. 휴일 자정에는 다음 영업일로 넘어간다
@Component
class BusinessDaySwitchJob {

    private static final Logger log = LoggerFactory.getLogger(BusinessDaySwitchJob.class);

    private final BusinessCalendar businessCalendar;
    private final ErrorReporter errorReporter;
    private final Clock clock;

    BusinessDaySwitchJob(BusinessCalendar businessCalendar, ErrorReporter errorReporter, Clock clock) {
        this.businessCalendar = businessCalendar;
        this.errorReporter = errorReporter;
        this.clock = clock;
    }

    // 앱 시작 때도 돈다. 자정에 앱이 내려가 있었으면 전날 영업일에 머물러 그 사이 거래가 전날 장부에 들어간다
    // 시작 때 실패하면 앱이 뜨지 않는다. 영업일이 틀린 채 거래를 받는 것보다 낫다
    // 함정: 이 트랜잭션에서 계좌 등 다른 행을 잠그지 않는다. 거래는 계좌 → 영업일 순서로 잠가 데드락이 난다
    @Scheduled(cron = "${pocketbank.business-day.switch-cron}", zone = "Asia/Seoul")
    @EventListener(ApplicationReadyEvent.class)
    @Transactional
    void switchBusinessDay() {
        LocalDate today = LocalDate.ofInstant(clock.instant(), DailyTransferLimit.BANK_ZONE);
        LocalDate target = businessCalendar.firstBusinessDayOnOrAfter(today);
        if (businessCalendar.advanceTo(target)) {
            log.info("business day switched to {}", target);
            warnIfNextYearHolidaysMissing(today);
        } else {
            log.debug("business day unchanged (target {})", target);
        }
    }

    // 영업일이 바뀔 때만 본다. 10분마다 보면 12월 내내 하루 144번 경고한다
    private void warnIfNextYearHolidaysMissing(LocalDate today) {
        int nextYear = today.getYear() + 1;
        if (today.getMonth() == Month.DECEMBER && !businessCalendar.hasHolidaysIn(nextYear)) {
            log.warn("holidays missing for next year nextYear={}", nextYear);
            errorReporter.reportMissingHolidays(nextYear);
        }
    }
}

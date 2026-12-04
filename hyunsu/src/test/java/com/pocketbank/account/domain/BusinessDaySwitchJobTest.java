package com.pocketbank.account.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

// 테스트 트랜잭션 안에서 현재 영업일을 바꾸고 전환한다. 롤백돼 다른 테스트에 남지 않는다
@DataJpaTest
@Import(AccountDomainTestConfig.class)
class BusinessDaySwitchJobTest {

    @Autowired
    BusinessCalendar businessCalendar;

    @Autowired
    JdbcClient jdbcClient;

    @Test
    void 자정에_평일이면_그날로_넘어간다() {
        setBusinessDate("2026-12-03"); // 목

        switchAt("2026-12-04T00:00:00"); // 금 00:00 KST

        assertThat(businessDate()).isEqualTo(LocalDate.of(2026, 12, 4));
    }

    @Test
    void 토요일_자정에는_다음_월요일로_넘어간다() {
        setBusinessDate("2026-12-04"); // 금

        switchAt("2026-12-05T00:00:00"); // 토

        assertThat(businessDate()).isEqualTo(LocalDate.of(2026, 12, 7));
    }

    @Test
    void 평일_휴일은_건너뛴다() {
        setBusinessDate("2026-12-24"); // 목

        switchAt("2026-12-25T00:00:00"); // 금, 성탄절

        assertThat(businessDate()).isEqualTo(LocalDate.of(2026, 12, 28));
    }

    @Test
    void 앞으로만_가서_이미_넘어간_영업일을_되돌리지_않는다() {
        setBusinessDate("2026-12-07"); // 토 자정에 이미 월요일로 넘어갔다

        switchAt("2026-12-06T09:00:00"); // 일요일에 앱이 다시 시작

        assertThat(businessDate()).isEqualTo(LocalDate.of(2026, 12, 7));
    }

    @Test
    void 자정을_놓쳤어도_다음_실행이_오늘_영업일로_따라잡는다() {
        setBusinessDate("2026-12-03"); // 목. 금 00:00 에 앱이 내려가 있었다

        switchAt("2026-12-04T09:30:00"); // 금 09:30 앱 시작

        assertThat(businessDate()).isEqualTo(LocalDate.of(2026, 12, 4));
    }

    private void switchAt(String kstDateTime) {
        Clock clock = Clock.fixed(
                LocalDateTime.parse(kstDateTime)
                        .atZone(DailyTransferLimit.BANK_ZONE)
                        .toInstant(),
                DailyTransferLimit.BANK_ZONE);
        new BusinessDaySwitchJob(businessCalendar, clock).switchBusinessDay();
    }

    private void setBusinessDate(String date) {
        jdbcClient
                .sql("UPDATE business_day SET business_date = CAST(:d AS DATE)")
                .param("d", date)
                .update();
    }

    private LocalDate businessDate() {
        return jdbcClient
                .sql("SELECT business_date FROM business_day")
                .query(LocalDate.class)
                .single();
    }
}

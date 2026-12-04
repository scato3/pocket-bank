package com.pocketbank.account.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.pocketbank.shared.ErrorReporter;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

// 테스트 트랜잭션 안에서 현재 영업일을 바꾸고 전환한다. 롤백돼 다른 테스트에 남지 않는다
// 휴일 누락은 휴일이 들어올 일이 없는 2099년으로 본다. 다음 해 휴일 마이그레이션이 들어와도 테스트가 비지 않는다
@DataJpaTest
@Import(AccountDomainTestConfig.class)
class BusinessDaySwitchJobTest {

    @Autowired
    BusinessCalendar businessCalendar;

    @Autowired
    JdbcClient jdbcClient;

    final ErrorReporter errorReporter = mock(ErrorReporter.class);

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

    @Test
    void 십이월에_넘어갔는데_내년_휴일이_없으면_경고한다() {
        setBusinessDate("2099-11-30"); // 월

        switchAt("2099-12-01T00:00:00"); // 화. 2100년 휴일은 없다

        verify(errorReporter).reportMissingHolidays(2100);
    }

    @Test
    void 내년_휴일이_있으면_경고하지_않는다() {
        setBusinessDate("2026-12-03");

        switchAt("2026-12-04T00:00:00"); // 2027년 휴일은 있다

        verify(errorReporter, never()).reportMissingHolidays(anyInt());
    }

    @Test
    void 십이월이_아니면_보지_않는다() {
        setBusinessDate("2099-11-27"); // 금

        switchAt("2099-11-30T00:00:00"); // 월

        verify(errorReporter, never()).reportMissingHolidays(anyInt());
    }

    @Test
    void 영업일이_바뀌지_않으면_보지_않는다() {
        setBusinessDate("2099-12-01");

        switchAt("2099-12-01T09:10:00");

        verify(errorReporter, never()).reportMissingHolidays(anyInt());
    }

    private void switchAt(String kstDateTime) {
        Clock clock = Clock.fixed(
                LocalDateTime.parse(kstDateTime)
                        .atZone(DailyTransferLimit.BANK_ZONE)
                        .toInstant(),
                DailyTransferLimit.BANK_ZONE);
        new BusinessDaySwitchJob(businessCalendar, errorReporter, clock).switchBusinessDay();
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

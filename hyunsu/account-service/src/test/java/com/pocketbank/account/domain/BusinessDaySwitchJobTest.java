package com.pocketbank.account.domain;

import static com.pocketbank.account.domain.AccountFixtures.deposit;
import static com.pocketbank.account.domain.AccountFixtures.open;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.pocketbank.shared.ErrorReporter;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

// 테스트 트랜잭션 안에서 현재 영업일을 바꾸고 전환한다. 롤백돼 다른 테스트에 남지 않는다
// 휴일 누락은 휴일이 들어올 일이 없는 2099년으로 본다. 다음 해 휴일 마이그레이션이 들어와도 테스트가 비지 않는다
// 전환만 보는 테스트는 마감을 가짜로 둔다. 진짜면 다른 테스트가 커밋한 전표의 회계일부터 2099년까지 매일 마감한다
// 마감 테스트는 다른 테스트의 전표와 섞이지 않게 1990년에서 거래한다(1990-01-01 은 월요일)
@DataJpaTest
@Import(AccountDomainTestConfig.class)
class BusinessDaySwitchJobTest {

    @Autowired
    BusinessCalendar businessCalendar;

    @Autowired
    DailyClosing dailyClosing;

    @Autowired
    TrialBalance trialBalance;

    @Autowired
    AccountService accountService;

    @Autowired
    JdbcClient jdbcClient;

    @Autowired
    EntityManager entityManager;

    final ErrorReporter errorReporter = mock(ErrorReporter.class);
    final AccountAlerts alerts = mock(AccountAlerts.class);
    final DailyClosing noClosing = mock(DailyClosing.class);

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

        verify(alerts).reportMissingHolidays(2100);
    }

    @Test
    void 내년_휴일이_있으면_경고하지_않는다() {
        setBusinessDate("2026-12-03");

        switchAt("2026-12-04T00:00:00"); // 2027년 휴일은 있다

        verify(alerts, never()).reportMissingHolidays(anyInt());
    }

    @Test
    void 십이월이_아니면_보지_않는다() {
        setBusinessDate("2099-11-27"); // 금

        switchAt("2099-11-30T00:00:00"); // 월

        verify(alerts, never()).reportMissingHolidays(anyInt());
    }

    @Test
    void 영업일이_바뀌지_않으면_보지_않는다() {
        setBusinessDate("2099-12-01");

        switchAt("2099-12-01T09:10:00");

        verify(alerts, never()).reportMissingHolidays(anyInt());
    }

    @Test
    void 영업일이_바뀌면_지난_날을_마감한다() {
        setBusinessDate("1990-01-01");
        deposit(accountService, open(accountService), "1000");

        job("1990-01-02T00:00:00", dailyClosing).switchBusinessDay();

        assertThat(closedDates()).containsExactly(LocalDate.of(1990, 1, 1));
    }

    @Test
    void 영업일이_그대로여도_밀린_날을_마감한다() {
        setBusinessDate("1990-01-01");
        deposit(accountService, open(accountService), "1000");
        setBusinessDate("1990-01-02"); // 자정 마감이 일시 오류로 실패했다

        job("1990-01-02T09:10:00", dailyClosing).switchBusinessDay();

        assertThat(closedDates()).containsExactly(LocalDate.of(1990, 1, 1));
    }

    @Test
    void 영업일이_그대로면_막힌_날을_다시_알리지_않는다() {
        setBusinessDate("1990-01-01");
        insertOneLineEntry(LocalDate.of(1990, 1, 1));
        setBusinessDate("1990-01-02");

        job("1990-01-02T09:10:00", dailyClosing).switchBusinessDay();

        assertThat(closedDates()).isEmpty();
        verify(alerts, never()).reportClosingBlocked(any(), anyInt());
    }

    @Test
    void 앱_시작_때_마감이_실패해도_전환은_남고_알린다() {
        setBusinessDate("1990-01-01");
        RuntimeException failure = new IllegalStateException("closing failed");
        DailyClosing failing = mock(DailyClosing.class);
        when(failing.findDatesToClose()).thenThrow(failure);

        job("1990-01-02T09:00:00", failing).switchAndCatchUpOnStartup();

        assertThat(businessDate()).isEqualTo(LocalDate.of(1990, 1, 2));
        verify(errorReporter).reportUnexpected(failure);
    }

    @Test
    void 앱_시작_때는_영업일이_그대로여도_밀린_날을_마감한다() {
        setBusinessDate("1990-01-01");
        deposit(accountService, open(accountService), "1000");
        setBusinessDate("1990-01-02"); // 1990-01-01 마감 전에 앱이 내려갔다

        job("1990-01-02T09:00:00", dailyClosing).switchAndCatchUpOnStartup();

        assertThat(closedDates()).containsExactly(LocalDate.of(1990, 1, 1));
    }

    @Test
    void 차대가_안_맞는_날이_있으면_그날부터_마감하지_않고_알린다() {
        setBusinessDate("1990-01-01");
        String account = open(accountService);
        deposit(accountService, account, "1000");
        setBusinessDate("1990-01-02");
        long unbalanced = insertOneLineEntry(LocalDate.of(1990, 1, 2));
        setBusinessDate("1990-01-03");
        deposit(accountService, account, "500");

        job("1990-01-04T00:00:00", dailyClosing).switchBusinessDay();

        // 1990-01-03 은 차대가 맞지만 전일 잔액(01-02 마감)이 없어 마감하지 않는다
        assertThat(closedDates()).containsExactly(LocalDate.of(1990, 1, 1));
        verify(alerts).reportClosingBlocked(LocalDate.of(1990, 1, 2), 1);
        assertThat(trialBalance.findUnbalancedEntryIds(LocalDate.of(1990, 1, 2)))
                .containsExactly(unbalanced);
    }

    private void switchAt(String kstDateTime) {
        job(kstDateTime, noClosing).switchBusinessDay();
    }

    private BusinessDaySwitchJob job(String kstDateTime, DailyClosing closing) {
        Clock clock = Clock.fixed(
                LocalDateTime.parse(kstDateTime)
                        .atZone(BusinessCalendar.BANK_ZONE)
                        .toInstant(),
                BusinessCalendar.BANK_ZONE);
        return new BusinessDaySwitchJob(
                businessCalendar, new PendingDaysCloser(closing, trialBalance, alerts), errorReporter, alerts, clock);
    }

    private long insertOneLineEntry(LocalDate accountingDate) {
        long entryId = jdbcClient
                .sql("INSERT INTO journal_entries (entry_type, posted_at, accounting_date)"
                        + " VALUES ('DEPOSIT', now(), :date) RETURNING id")
                .param("date", accountingDate)
                .query(Long.class)
                .single();
        jdbcClient
                .sql("INSERT INTO journal_lines (journal_entry_id, ledger_account, side, amount)"
                        + " VALUES (:entry, 'CASH', 'DEBIT', 100)")
                .param("entry", entryId)
                .update();
        return entryId;
    }

    private List<LocalDate> closedDates() {
        return jdbcClient
                .sql("SELECT business_date FROM daily_closings WHERE business_date < DATE '1991-01-01'"
                        + " ORDER BY business_date")
                .query(LocalDate.class)
                .list();
    }

    private void setBusinessDate(String date) {
        entityManager.flush();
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

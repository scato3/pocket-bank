package com.pocketbank.account.domain;

import static com.pocketbank.TestAccounts.idOf;
import static com.pocketbank.TestIdempotencyKeys.newKey;
import static com.pocketbank.account.domain.AccountFixtures.deposit;
import static com.pocketbank.account.domain.AccountFixtures.open;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;

import com.pocketbank.TestcontainersConfiguration;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

// 다른 테스트가 커밋한 전표와 섞이지 않게 1990년 영업일에서 거래한다. 모두 테스트 트랜잭션 안이라 롤백된다
// 전제: 마감 행(daily_closings)을 커밋해 남기는 테스트가 없다. 남으면 마감할 날짜가 그 다음 날부터라 1990년이 빠진다
// 1990-01-01 은 월요일이다
@DataJpaTest
@Import(AccountDomainTestConfig.class)
class DailyClosingTest {

    static final LocalDate MON = LocalDate.of(1990, 1, 1);

    @Autowired
    AccountService accountService;

    @Autowired
    DailyClosing dailyClosing;

    @Autowired
    TrialBalance trialBalance;

    @Autowired
    JdbcClient jdbcClient;

    @Autowired
    EntityManager entityManager;

    @Test
    void 마감할_날짜는_마지막_마감_다음부터_현재_영업일_전까지의_영업일과_전표가_있는_날이다() {
        businessDate(MON.plusDays(4)); // 금
        String account = open(accountService);
        deposit(accountService, account, "1000");
        businessDate(MON.plusDays(5)); // 토: 소급한 전표처럼 주말 회계일
        deposit(accountService, account, "200");
        businessDate(MON.plusDays(9)); // 다음 주 수

        assertThat(dailyClosing.findDatesToClose())
                .containsExactly(MON.plusDays(4), MON.plusDays(5), MON.plusDays(7), MON.plusDays(8));

        dailyClosing.close(MON.plusDays(4));

        assertThat(dailyClosing.findDatesToClose()).containsExactly(MON.plusDays(5), MON.plusDays(7), MON.plusDays(8));
    }

    @Test
    void 평일_휴일은_전표가_없으면_마감하지_않는다() {
        businessDate(MON);
        deposit(accountService, open(accountService), "1000");
        // 휴일은 앱 계정이 쓸 수 없어 소유자 세션으로 넣고 커밋한다. 끝나면 지운다
        LocalDate holiday = MON.plusDays(1);
        owner().sql("INSERT INTO holidays (holiday_date, name) VALUES (:date, '테스트 휴일')")
                .param("date", holiday)
                .update();
        try {
            businessDate(MON.plusDays(3));

            assertThat(dailyClosing.findDatesToClose()).containsExactly(MON, MON.plusDays(2));
        } finally {
            owner().sql("DELETE FROM holidays WHERE holiday_date = :date")
                    .param("date", holiday)
                    .update();
        }
    }

    @Test
    void 마감할_날이_없으면_빈_목록이다() {
        businessDate(MON);
        deposit(accountService, open(accountService), "1000");

        // 전표는 현재 영업일 것뿐이고 현재 영업일은 마감하지 않는다
        assertThat(dailyClosing.findDatesToClose()).isEmpty();
    }

    @Test
    void 마감하면_계정과목별_일계와_거래가_있던_계좌의_마감_잔액이_남고_다음_날_전일_잔액으로_이어진다() {
        businessDate(MON);
        String a = open(accountService);
        String b = open(accountService, "김철수");
        deposit(accountService, a, "1000");
        businessDate(MON.plusDays(1));
        accountService.withdraw(newKey(), a, new BigDecimal("300"));
        accountService.transfer(newKey(), a, b, new BigDecimal("200"));
        businessDate(MON.plusDays(2));

        dailyClosing.close(MON);
        dailyClosing.close(MON.plusDays(1));

        // (계정과목, 전일, 차변, 대변, 마감). 현금은 차변이, 고객예금은 대변이 정상 방향이다
        assertThat(ledgerBalances(MON))
                .containsExactly(
                        tuple("CASH", 0L, 1000L, 0L, 1000L),
                        tuple("CUSTOMER_DEPOSIT", 0L, 0L, 1000L, 1000L),
                        tuple("INTERBANK_PAYABLE", 0L, 0L, 0L, 0L));
        assertThat(ledgerBalances(MON.plusDays(1)))
                .containsExactly(
                        tuple("CASH", 1000L, 0L, 300L, 700L),
                        tuple("CUSTOMER_DEPOSIT", 1000L, 500L, 200L, 700L),
                        tuple("INTERBANK_PAYABLE", 0L, 0L, 0L, 0L));
        // 거래가 없던 b 는 첫날 행이 없다
        assertThat(accountBalances(MON)).containsExactly(tuple(idOf(jdbcClient, a), 1000L));
        assertThat(accountBalances(MON.plusDays(1)))
                .containsExactlyInAnyOrder(tuple(idOf(jdbcClient, a), 500L), tuple(idOf(jdbcClient, b), 200L));
        assertThat(closedDates()).containsExactly(MON, MON.plusDays(1));
    }

    @Test
    void 거래가_뜸한_계좌는_며칠_전_마감_잔액에서_이어지고_거래_없는_날도_일계가_남는다() {
        businessDate(MON);
        String account = open(accountService);
        deposit(accountService, account, "1000");
        businessDate(MON.plusDays(3));
        deposit(accountService, account, "50");
        businessDate(MON.plusDays(4));

        for (LocalDate date : dailyClosing.findDatesToClose()) {
            dailyClosing.close(date);
        }

        assertThat(closedDates()).containsExactly(MON, MON.plusDays(1), MON.plusDays(2), MON.plusDays(3));
        assertThat(ledgerBalances(MON.plusDays(2)))
                .containsExactly(
                        tuple("CASH", 1000L, 0L, 0L, 1000L),
                        tuple("CUSTOMER_DEPOSIT", 1000L, 0L, 0L, 1000L),
                        tuple("INTERBANK_PAYABLE", 0L, 0L, 0L, 0L));
        assertThat(accountBalances(MON.plusDays(2))).isEmpty();
        assertThat(accountBalances(MON.plusDays(3))).containsExactly(tuple(idOf(jdbcClient, account), 1050L));
    }

    @Test
    void 같은_날_취소한_거래는_원거래와_역분개가_그날_차변과_대변에_모두_들어간다() {
        businessDate(MON);
        String account = open(accountService);
        var original = accountService.deposit(newKey(), account, new BigDecimal("1000"));
        accountService.cancel(newKey(), account, original.transactionId());
        businessDate(MON.plusDays(1));

        dailyClosing.close(MON);

        assertThat(ledgerBalances(MON))
                .containsExactly(
                        tuple("CASH", 0L, 1000L, 1000L, 0L),
                        tuple("CUSTOMER_DEPOSIT", 0L, 1000L, 1000L, 0L),
                        tuple("INTERBANK_PAYABLE", 0L, 0L, 0L, 0L));
        assertThat(accountBalances(MON)).containsExactly(tuple(idOf(jdbcClient, account), 0L));
    }

    @Test
    void 그날_차대가_맞지_않는_전표와_줄이_없는_전표를_찾는다() {
        businessDate(MON);
        String account = open(accountService);
        deposit(accountService, account, "1000");
        long oneLine = insertEntry(MON);
        jdbcClient
                .sql("INSERT INTO journal_lines (journal_entry_id, ledger_account, side, amount)"
                        + " VALUES (:entry, 'CASH', 'DEBIT', 100)")
                .param("entry", oneLine)
                .update();
        long noLines = insertEntry(MON);
        insertEntry(MON.plusDays(1));

        assertThat(trialBalance.findUnbalancedEntryIds(MON)).containsExactly(oneLine, noLines);
    }

    private void businessDate(LocalDate date) {
        entityManager.flush();
        jdbcClient
                .sql("UPDATE business_day SET business_date = :date")
                .param("date", date)
                .update();
    }

    // 자동 커밋 연결이다
    private static JdbcClient owner() {
        return JdbcClient.create(TestcontainersConfiguration.ownerDataSource());
    }

    private long insertEntry(LocalDate accountingDate) {
        entityManager.flush();
        return jdbcClient
                .sql("INSERT INTO journal_entries (entry_type, posted_at, accounting_date)"
                        + " VALUES ('DEPOSIT', now(), :date) RETURNING id")
                .param("date", accountingDate)
                .query(Long.class)
                .single();
    }

    private List<Tuple> ledgerBalances(LocalDate date) {
        return jdbcClient
                .sql("SELECT ledger_account, opening_balance, debit_total, credit_total, closing_balance"
                        + " FROM daily_ledger_balances WHERE business_date = :date ORDER BY ledger_account")
                .param("date", date)
                .query((rs, row) -> tuple(rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5)))
                .list();
    }

    private List<Tuple> accountBalances(LocalDate date) {
        return jdbcClient
                .sql("SELECT account_id, closing_balance FROM daily_account_balances WHERE business_date = :date")
                .param("date", date)
                .query((rs, row) -> tuple(rs.getLong(1), rs.getLong(2)))
                .list();
    }

    private List<LocalDate> closedDates() {
        return jdbcClient
                .sql("SELECT business_date FROM daily_closings WHERE business_date >= :from ORDER BY business_date")
                .param("from", MON)
                .query(LocalDate.class)
                .list();
    }
}

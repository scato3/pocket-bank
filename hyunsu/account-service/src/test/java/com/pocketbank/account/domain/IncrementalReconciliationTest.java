package com.pocketbank.account.domain;

import static com.pocketbank.TestAccounts.idOf;
import static com.pocketbank.account.domain.AccountFixtures.deposit;
import static com.pocketbank.account.domain.AccountFixtures.open;
import static org.assertj.core.api.Assertions.assertThat;

import jakarta.persistence.EntityManager;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

// 매일 대사(마지막 마감 뒤만)와 주간 전수 대사가 보는 범위
// DailyClosingTest 처럼 1990년 영업일에서 거래하고 마감한다. 모두 테스트 트랜잭션 안이라 롤백된다
@DataJpaTest
@Import(AccountDomainTestConfig.class)
class IncrementalReconciliationTest {

    static final LocalDate MON = LocalDate.of(1990, 1, 1);

    @Autowired
    AccountService accountService;

    @Autowired
    DailyClosing dailyClosing;

    @Autowired
    LedgerReconciliation ledgerReconciliation;

    @Autowired
    TrialBalance trialBalance;

    @Autowired
    JdbcClient jdbcClient;

    @Autowired
    EntityManager entityManager;

    @Test
    void 마감한_날은_마감_잔액으로_잇고_마감_뒤_원장을_더해_잔액과_비교한다() {
        businessDate(MON);
        String account = open(accountService);
        deposit(accountService, account, "1000");
        businessDate(MON.plusDays(1));
        deposit(accountService, account, "200");
        businessDate(MON.plusDays(2));
        dailyClosing.close(MON);
        dailyClosing.close(MON.plusDays(1));
        deposit(accountService, account, "50");
        entityManager.flush();
        long accountId = idOf(jdbcClient, account);

        assertThat(ledgerReconciliation.findMismatchedAccountIdsSinceLastClosing())
                .doesNotContain(accountId);

        setBalance(account, "1249");

        assertThat(ledgerReconciliation.findMismatchedAccountIdsSinceLastClosing())
                .contains(accountId);
    }

    @Test
    void 마감한_날_사이에_거래가_없던_계좌도_며칠_전_마감_잔액에서_잇는다() {
        businessDate(MON);
        String account = open(accountService);
        deposit(accountService, account, "1000");
        businessDate(MON.plusDays(2));
        dailyClosing.close(MON);
        dailyClosing.close(MON.plusDays(1));
        deposit(accountService, account, "50");
        entityManager.flush();

        assertThat(ledgerReconciliation.findMismatchedAccountIdsSinceLastClosing())
                .doesNotContain(idOf(jdbcClient, account));
    }

    @Test
    void 마감하지_않은_날의_불균형_전표는_매일_대사가_찾는다() {
        businessDate(MON);
        deposit(accountService, open(accountService), "1000");
        businessDate(MON.plusDays(1));
        dailyClosing.close(MON);
        long unbalanced = insertEntry(MON.plusDays(1));
        insertLine(unbalanced, "'CASH'", "NULL", "DEBIT", 100);

        assertThat(trialBalance.findUnbalancedEntryIdsSinceLastClosing()).contains(unbalanced);
    }

    // 마감한 날은 마감 전에 검사했고 앱 계정은 원장을 고치거나 지울 수 없다. 그래도 줄을 덧붙일 수는 있어 주간 전수 대사가 잡는다
    @Test
    void 마감한_날_전표에_덧붙은_줄은_매일_대사가_못_보고_전수_대사가_잡는다() {
        businessDate(MON);
        String account = open(accountService);
        deposit(accountService, account, "1000");
        businessDate(MON.plusDays(1));
        dailyClosing.close(MON);
        long accountId = idOf(jdbcClient, account);
        long closedDayEntry = jdbcClient
                .sql("SELECT id FROM journal_entries WHERE accounting_date = :date ORDER BY id LIMIT 1")
                .param("date", MON)
                .query(Long.class)
                .single();
        insertLine(closedDayEntry, "'CUSTOMER_DEPOSIT'", String.valueOf(accountId), "CREDIT", 100);

        assertThat(ledgerReconciliation.findMismatchedAccountIdsSinceLastClosing())
                .doesNotContain(accountId);
        assertThat(trialBalance.findUnbalancedEntryIdsSinceLastClosing()).doesNotContain(closedDayEntry);
        assertThat(ledgerReconciliation.findMismatchedAccountIds()).contains(accountId);
        assertThat(trialBalance.findUnbalancedEntryIds()).contains(closedDayEntry);
    }

    private void businessDate(LocalDate date) {
        entityManager.flush();
        jdbcClient
                .sql("UPDATE business_day SET business_date = :date")
                .param("date", date)
                .update();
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

    private void insertLine(long entryId, String ledgerAccount, String accountId, String side, long amount) {
        jdbcClient
                .sql("INSERT INTO journal_lines (journal_entry_id, ledger_account, account_id, side, amount)"
                        + " VALUES (:entry, " + ledgerAccount + ", " + accountId + ", :side, :amount)")
                .param("entry", entryId)
                .param("side", side)
                .param("amount", amount)
                .update();
    }

    private void setBalance(String accountNumber, String balance) {
        jdbcClient
                .sql("UPDATE accounts SET balance = CAST(:balance AS NUMERIC) WHERE account_number = :no")
                .param("balance", balance)
                .param("no", accountNumber)
                .update();
    }
}

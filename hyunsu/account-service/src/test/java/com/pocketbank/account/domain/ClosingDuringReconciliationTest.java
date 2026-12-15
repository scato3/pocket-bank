package com.pocketbank.account.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import com.pocketbank.TestcontainersConfiguration;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

// 매일 잔액 대사가 마지막 마감일을 읽은 직후 다음 날 마감이 커밋되는 경우
// 마감은 다른 세션이 커밋해야 해서 소유자 연결(자동 커밋)로 넣고 끝나면 지운다. 다른 테스트는 커밋된 마감 행이 없다고 가정한다
@DataJpaTest
@Import(AccountDomainTestConfig.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class ClosingDuringReconciliationTest {

    static final LocalDate D1 = LocalDate.of(1980, 1, 1);
    static final LocalDate D2 = D1.plusDays(1);

    @Autowired
    JdbcClient jdbcClient;

    @Autowired
    BatchReadTransaction batchReadTransaction;

    final JdbcClient owner = JdbcClient.create(TestcontainersConfiguration.ownerDataSource());

    long accountId;

    @AfterEach
    void deleteCommittedRows() {
        owner.sql("DELETE FROM daily_account_balances WHERE business_date IN (:d1, :d2)")
                .param("d1", D1)
                .param("d2", D2)
                .update();
        owner.sql("DELETE FROM daily_closings WHERE business_date IN (:d1, :d2)")
                .param("d1", D1)
                .param("d2", D2)
                .update();
        owner.sql("DELETE FROM journal_lines WHERE account_id = :id OR journal_entry_id IN"
                        + " (SELECT id FROM journal_entries WHERE accounting_date IN (:d1, :d2))")
                .param("id", accountId)
                .param("d1", D1)
                .param("d2", D2)
                .update();
        owner.sql("DELETE FROM journal_entries WHERE accounting_date IN (:d1, :d2)")
                .param("d1", D1)
                .param("d2", D2)
                .update();
        owner.sql("DELETE FROM accounts WHERE id = :id").param("id", accountId).update();
    }

    @Test
    void 마감일을_읽은_뒤_다음_날_마감이_끝나도_그날_원장을_두_번_더하지_않는다() {
        // D1 입금 1000(마감, 마감 잔액 1000), D2 입금 200(아직 마감 전). 잔액 1200
        accountId = owner.sql(
                        "INSERT INTO accounts (account_number, owner_id, owner_name, balance, status, opened_at)"
                                + " VALUES (:no, '00000000-0000-0000-0000-00000000c0de', '경쟁', 1200, 'ACTIVE', now()) RETURNING id")
                .param("no", "1980" + System.nanoTime() % 100_000_000)
                .query(Long.class)
                .single();
        deposit(D1, 1000);
        deposit(D2, 200);
        commitClosing(D1, 1000);
        DailyClosing closingDuringRead = spy(new DailyClosing(jdbcClient, Clock.systemUTC()));
        doAnswer(invocation -> {
                    Object lastClosed = invocation.callRealMethod();
                    commitClosing(D2, 1200);
                    return lastClosed;
                })
                .when(closingDuringRead)
                .lastClosedDate();
        LedgerReconciliation reconciliation = new LedgerReconciliation(jdbcClient, closingDuringRead);

        List<Long> mismatched = batchReadTransaction.run(
                Duration.ofMinutes(2), reconciliation::findMismatchedAccountIdsSinceLastClosing);

        assertThat(mismatched).doesNotContain(accountId);
    }

    private void deposit(LocalDate date, long amount) {
        long entryId = owner.sql("INSERT INTO journal_entries (entry_type, posted_at, accounting_date)"
                        + " VALUES ('DEPOSIT', now(), :date) RETURNING id")
                .param("date", date)
                .query(Long.class)
                .single();
        owner.sql("INSERT INTO journal_lines (journal_entry_id, ledger_account, account_id, side, amount) VALUES"
                        + " (:entry, 'CASH', NULL, 'DEBIT', :amount),"
                        + " (:entry, 'CUSTOMER_DEPOSIT', :account, 'CREDIT', :amount)")
                .param("entry", entryId)
                .param("account", accountId)
                .param("amount", amount)
                .update();
    }

    private void commitClosing(LocalDate date, long closingBalance) {
        owner.sql("INSERT INTO daily_closings (business_date, closed_at) VALUES (:date, now())")
                .param("date", date)
                .update();
        owner.sql("INSERT INTO daily_account_balances (business_date, account_id, closing_balance)"
                        + " VALUES (:date, :account, :balance)")
                .param("date", date)
                .param("account", accountId)
                .param("balance", closingBalance)
                .update();
    }
}

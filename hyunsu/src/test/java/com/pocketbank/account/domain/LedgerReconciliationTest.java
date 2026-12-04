package com.pocketbank.account.domain;

import static com.pocketbank.TestAccounts.idOf;
import static com.pocketbank.account.domain.AccountFixtures.deposit;
import static com.pocketbank.account.domain.AccountFixtures.open;
import static org.assertj.core.api.Assertions.assertThat;

import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

@DataJpaTest
@Import(AccountDomainTestConfig.class)
// 대사는 DB 의 모든 계좌를 본다. 공유 컨테이너에 다른 테스트 클래스의 데이터가 있을 수 있어 이 테스트가 만든 계좌만 단언한다
class LedgerReconciliationTest {

    @Autowired
    AccountService accountService;

    @Autowired
    LedgerReconciliation ledgerReconciliation;

    @Autowired
    EntityManager entityManager;

    @Autowired
    JdbcClient jdbcClient;

    @Test
    void 입금만_했다면_원장과_잔액이_어긋난_계좌가_없다() {
        String first = open(accountService);
        String second = open(accountService, "김철수");
        deposit(accountService, first, "1000");
        deposit(accountService, first, "2500");
        deposit(accountService, second, "700");
        entityManager.flush();

        assertThat(ledgerReconciliation.findMismatchedAccountIds())
                .doesNotContain(idOf(jdbcClient, first), idOf(jdbcClient, second));
    }

    @Test
    void 거래가_없는_계좌는_잔액_0이면_맞는다() {
        String accountNumber = open(accountService);
        entityManager.flush();

        assertThat(ledgerReconciliation.findMismatchedAccountIds()).doesNotContain(idOf(jdbcClient, accountNumber));
    }

    @Test
    void 원장_없이_잔액만_바뀐_계좌를_찾는다() {
        String accountNumber = open(accountService);
        entityManager.flush();
        setBalance(accountNumber, "5000");

        assertThat(ledgerReconciliation.findMismatchedAccountIds()).contains(idOf(jdbcClient, accountNumber));
    }

    @Test
    void 원장보다_잔액이_많거나_적은_계좌를_찾는다() {
        String more = open(accountService);
        String less = open(accountService, "김철수");
        deposit(accountService, more, "1000");
        deposit(accountService, less, "1000");
        entityManager.flush();
        setBalance(more, "1001");
        setBalance(less, "999");

        assertThat(ledgerReconciliation.findMismatchedAccountIds())
                .contains(idOf(jdbcClient, more), idOf(jdbcClient, less));
    }

    @Test
    void 고객예금_차변_줄은_잔액에서_뺀다() {
        String accountNumber = open(accountService);
        deposit(accountService, accountNumber, "1000");
        entityManager.flush();
        long accountId = idOf(jdbcClient, accountNumber);
        long entryId = jdbcClient
                .sql(
                        "INSERT INTO journal_entries (entry_type, posted_at, accounting_date) VALUES ('WITHDRAWAL', now(), (SELECT business_date FROM business_day)) RETURNING id")
                .query(Long.class)
                .single();
        jdbcClient
                .sql("INSERT INTO journal_lines (journal_entry_id, ledger_account, account_id, side, amount) VALUES"
                        + " (:entry, 'CUSTOMER_DEPOSIT', :account, 'DEBIT', 300),"
                        + " (:entry, 'CASH', NULL, 'CREDIT', 300)")
                .param("entry", entryId)
                .param("account", accountId)
                .update();
        setBalance(accountNumber, "700");

        assertThat(ledgerReconciliation.findMismatchedAccountIds()).doesNotContain(idOf(jdbcClient, accountNumber));
    }

    private void setBalance(String accountNumber, String balance) {
        jdbcClient
                .sql("UPDATE accounts SET balance = CAST(:balance AS NUMERIC) WHERE account_number = :no")
                .param("balance", balance)
                .param("no", accountNumber)
                .update();
    }
}

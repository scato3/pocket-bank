package com.pocketbank.account.domain;

import static org.assertj.core.api.Assertions.assertThat;

import com.pocketbank.TestcontainersConfiguration;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.Clock;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({
    TestcontainersConfiguration.class,
    AccountService.class,
    LedgerReconciliation.class,
    LedgerReconciliationTest.ClockConfig.class
})
// 대사는 DB 의 모든 계좌를 본다. 공유 컨테이너에 다른 테스트 클래스의 데이터가 있을 수 있어 이 테스트가 만든 계좌만 단언한다
class LedgerReconciliationTest {

    @TestConfiguration
    static class ClockConfig {
        @Bean
        Clock clock() {
            return Clock.systemUTC();
        }
    }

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
        String first = accountService.open("홍길동").accountNumber();
        String second = accountService.open("김철수").accountNumber();
        accountService.deposit(first, new BigDecimal("1000"));
        accountService.deposit(first, new BigDecimal("2500"));
        accountService.deposit(second, new BigDecimal("700"));
        entityManager.flush();

        assertThat(ledgerReconciliation.findAccountsWithBalanceMismatch()).doesNotContain(first, second);
    }

    @Test
    void 거래가_없는_계좌는_잔액_0이면_맞는다() {
        String accountNumber = accountService.open("홍길동").accountNumber();
        entityManager.flush();

        assertThat(ledgerReconciliation.findAccountsWithBalanceMismatch()).doesNotContain(accountNumber);
    }

    @Test
    void 원장_없이_잔액만_바뀐_계좌를_찾는다() {
        // 원장 줄이 하나도 없는 계좌도 비교 대상이어야 한다
        String accountNumber = accountService.open("홍길동").accountNumber();
        entityManager.flush();
        jdbcClient
                .sql("UPDATE accounts SET balance = 5000 WHERE account_number = :no")
                .param("no", accountNumber)
                .update();

        assertThat(ledgerReconciliation.findAccountsWithBalanceMismatch()).contains(accountNumber);
    }

    @Test
    void 원장보다_잔액이_많거나_적은_계좌를_찾는다() {
        String more = accountService.open("홍길동").accountNumber();
        String less = accountService.open("김철수").accountNumber();
        accountService.deposit(more, new BigDecimal("1000"));
        accountService.deposit(less, new BigDecimal("1000"));
        entityManager.flush();
        setBalance(more, "1001");
        setBalance(less, "999");

        assertThat(ledgerReconciliation.findAccountsWithBalanceMismatch()).contains(more, less);
    }

    @Test
    void 고객예금_차변_줄은_잔액에서_뺀다() {
        // 출금(레슨 4)처럼 고객예금이 차변에 오는 전표. 계정과목표의 정상 방향(대변)과 반대라 뺀다
        // 전표 종류는 아직 DEPOSIT 만 허용돼(V3 CHECK) DEPOSIT 으로 넣는다. 대사는 종류를 보지 않는다
        String accountNumber = accountService.open("홍길동").accountNumber();
        accountService.deposit(accountNumber, new BigDecimal("1000"));
        entityManager.flush();
        long accountId = jdbcClient
                .sql("SELECT id FROM accounts WHERE account_number = :no")
                .param("no", accountNumber)
                .query(Long.class)
                .single();
        long entryId = jdbcClient
                .sql("INSERT INTO journal_entries (entry_type, posted_at) VALUES ('DEPOSIT', now()) RETURNING id")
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

        assertThat(ledgerReconciliation.findAccountsWithBalanceMismatch()).doesNotContain(accountNumber);
    }

    private void setBalance(String accountNumber, String balance) {
        jdbcClient
                .sql("UPDATE accounts SET balance = CAST(:balance AS NUMERIC) WHERE account_number = :no")
                .param("balance", balance)
                .param("no", accountNumber)
                .update();
    }
}

package com.pocketbank.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.pocketbank.TestcontainersConfiguration;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.JdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;

// 엔티티를 거치지 않고 SQL 로 넣는다: 앱 코드 검사는 배치·수동 SQL 을 못 막고, DB 제약은 어떤 경로든 막는다
@JdbcTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE) // 없으면 H2 로 바뀐다
@Import(TestcontainersConfiguration.class)
class AccountTableConstraintTest {

    @Autowired
    JdbcClient jdbcClient;

    @Test
    void 같은_계좌번호로_두_번_저장하면_DB가_거부한다() {
        insertAccount("T-0000000001", "0", "ACTIVE");

        assertThatThrownBy(() -> insertAccount("T-0000000001", "0", "ACTIVE"))
                .isInstanceOf(DuplicateKeyException.class)
                .hasMessageContaining("uq_accounts_account_number");
    }

    @Test
    void 잔액이_음수인_계좌는_DB가_거부한다() {
        assertThatThrownBy(() -> insertAccount("T-0000000002", "-1", "ACTIVE"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_accounts_balance_non_negative");
    }

    @Test
    void 정지와_해지_상태는_DB가_받는다() {
        insertAccount("T-0000000006", "0", "SUSPENDED");
        insertAccount("T-0000000007", "0", "CLOSED");

        assertThat(jdbcClient
                        .sql("SELECT COUNT(*) FROM accounts WHERE account_number IN ('T-0000000006', 'T-0000000007')")
                        .query(Long.class)
                        .single())
                .isEqualTo(2L);
    }

    @Test
    void 잔액이_남은_해지_계좌는_DB가_거부한다() {
        assertThatThrownBy(() -> insertAccount("T-0000000008", "1", "CLOSED"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_accounts_closed_zero_balance");
    }

    @Test
    void 정의되지_않은_상태값은_DB가_거부한다() {
        // 수동 SQL 로 들어온 오타 값은 나중에 JPA 가 읽을 때 터진다
        assertThatThrownBy(() -> insertAccount("T-0000000003", "0", "ACTIV"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_accounts_status");
    }

    @Test
    void 잔액을_지정하지_않으면_0으로_저장된다() {
        jdbcClient
                .sql("INSERT INTO accounts (account_number, owner_name, status, opened_at)"
                        + " VALUES ('T-0000000004', '홍길동', 'ACTIVE', now())")
                .update();

        BigDecimal balance = jdbcClient
                .sql("SELECT balance FROM accounts WHERE account_number = 'T-0000000004'")
                .query(BigDecimal.class)
                .single();
        assertThat(balance).isEqualByComparingTo("0"); // equals 는 0 과 0.00 을 다르게 본다
    }

    @Test
    void 소수_잔액은_DB가_거부하지_않고_반올림해_저장한다() {
        insertAccount("T-0000000005", "100.5", "ACTIVE");

        BigDecimal balance = jdbcClient
                .sql("SELECT balance FROM accounts WHERE account_number = 'T-0000000005'")
                .query(BigDecimal.class)
                .single();
        assertThat(balance).isEqualByComparingTo("101");
    }

    private void insertAccount(String accountNumber, String balance, String status) {
        jdbcClient
                .sql("INSERT INTO accounts (account_number, owner_name, balance, status, opened_at)"
                        // 금액은 double 을 거치지 않게 문자열로 넘기고 CAST 한다
                        + " VALUES (:no, '홍길동', CAST(:balance AS NUMERIC), :status, now())")
                .param("no", accountNumber)
                .param("balance", balance)
                .param("status", status)
                .update();
    }
}

package com.pocketbank.account;

import static org.assertj.core.api.Assertions.assertThat;

import com.pocketbank.TestcontainersConfiguration;
import com.pocketbank.account.domain.AccountService;
import java.math.BigDecimal;
import java.time.Clock;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

// 정문이 서비스에 제대로 연결되고, 정문에 트랜잭션 설정을 잘못 얹지 않았는지 확인한다
// (확인: AccountApi 에 @Transactional(readOnly = true)를 걸면 개설은 "cannot execute nextval() in a read-only transaction",
// 입금은 "cannot execute INSERT in a read-only transaction"으로 실패한다)
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({TestcontainersConfiguration.class, AccountApi.class, AccountService.class, AccountApiTest.ClockConfig.class})
class AccountApiTest {

    @TestConfiguration
    static class ClockConfig {
        @Bean
        Clock clock() {
            return Clock.systemUTC();
        }
    }

    @Autowired
    AccountApi accountApi;

    @Autowired
    JdbcClient jdbcClient;

    @Autowired
    PlatformTransactionManager transactionManager;

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED) // 운영처럼 정문 → 서비스가 스스로 트랜잭션을 연다
    void 정문으로_계좌를_개설하면_결과_객체를_받는다() {
        AccountResult result = accountApi.open("홍길동");
        try {
            assertThat(result.accountNumber()).matches("100-\\d{10}");
            assertThat(result.ownerName()).isEqualTo("홍길동");
            assertThat(result.balance()).isEqualByComparingTo("0");
            assertThat(result.status()).isEqualTo(AccountStatus.ACTIVE);
            // 반환값만 보면 커밋이 안 돼도 통과하므로, 다른 세션에서 실제로 저장됐는지 센다
            assertThat(jdbcClient
                            .sql("SELECT COUNT(*) FROM accounts WHERE account_number = :no")
                            .param("no", result.accountNumber())
                            .query(Long.class)
                            .single())
                    .isEqualTo(1L);
        } finally {
            deleteCommitted(result.accountNumber());
        }
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void 정문으로_입금하면_잔액과_원장이_함께_커밋된다() {
        String accountNumber = accountApi.open("홍길동").accountNumber();
        try {
            AccountResult result = accountApi.deposit(accountNumber, new BigDecimal("1234"));

            assertThat(result.accountNumber()).isEqualTo(accountNumber);
            assertThat(result.balance()).isEqualByComparingTo("1234");
            assertThat(jdbcClient
                            .sql("SELECT balance::text FROM accounts WHERE account_number = :no")
                            .param("no", accountNumber)
                            .query(String.class)
                            .single())
                    .isEqualTo("1234");
            assertThat(jdbcClient
                            .sql("SELECT COUNT(*) FROM journal_lines WHERE account_id ="
                                    + " (SELECT id FROM accounts WHERE account_number = :no)")
                            .param("no", accountNumber)
                            .query(Long.class)
                            .single())
                    .isEqualTo(1L);
        } finally {
            deleteCommitted(accountNumber);
        }
    }

    // 커밋된 데이터라 직접 지운다(공유 컨테이너 규칙). 리포지토리는 domain 안이라 SQL 로 지운다
    // 순서와 트랜잭션이 필요한 이유는 AccountServiceTest.deleteCommitted
    private void deleteCommitted(String accountNumber) {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            List<Long> entryIds = jdbcClient
                    .sql("SELECT DISTINCT journal_entry_id FROM journal_lines WHERE account_id ="
                            + " (SELECT id FROM accounts WHERE account_number = :no)")
                    .param("no", accountNumber)
                    .query(Long.class)
                    .list();
            if (!entryIds.isEmpty()) {
                jdbcClient
                        .sql("DELETE FROM journal_lines WHERE journal_entry_id IN (:ids)")
                        .param("ids", entryIds)
                        .update();
                jdbcClient
                        .sql("DELETE FROM journal_entries WHERE id IN (:ids)")
                        .param("ids", entryIds)
                        .update();
            }
            jdbcClient
                    .sql("DELETE FROM accounts WHERE account_number = :no")
                    .param("no", accountNumber)
                    .update();
        });
        assertThat(jdbcClient
                        .sql("SELECT COUNT(*) FROM accounts WHERE account_number = :no")
                        .param("no", accountNumber)
                        .query(Long.class)
                        .single())
                .isZero();
    }
}

package com.pocketbank.account.domain;

import static com.pocketbank.TestIdempotencyKeys.newKey;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.pocketbank.TestAccounts;
import com.pocketbank.TestcontainersConfiguration;
import com.pocketbank.account.IdempotencyKey;
import com.zaxxer.hikari.HikariDataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.orm.jpa.JpaSystemException;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

// 락이 아닌 이유로 DB 가 멈출 때(느린 디스크·인덱스 등) 거래가 끝없이 커넥션과 계좌 락을 쥐지 않는지 본다
// 느린 문장은 테스트에서만 원장 줄 INSERT 에 거는 트리거로 만든다. 정해 둔 금액의 줄만 느리게 해 다른 테스트에 걸리지 않는다
@DataJpaTest
@Import(AccountDomainTestConfig.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Timeout(60)
class DbTimeoutTest {

    // 이 금액의 원장 줄만 느려진다
    private static final BigDecimal SLOW_AMOUNT = new BigDecimal("7777");

    @Autowired
    AccountService accountService;

    @Autowired
    JdbcClient jdbcClient;

    @Autowired
    PlatformTransactionManager transactionManager;

    @Autowired
    DataSource dataSource;

    // 트리거는 앱 계정 권한으로 만들 수 없어 소유자로 접속한다. 컨테이너가 뜬 뒤에 만든다
    JdbcClient owner;

    final List<String> committedAccounts = new ArrayList<>();

    String accountNumber;

    @BeforeEach
    void 계좌_준비() {
        owner = JdbcClient.create(TestcontainersConfiguration.ownerDataSource());
        accountNumber = accountService.open("홍길동").accountNumber();
        committedAccounts.add(accountNumber);
        accountService.deposit(newKey(), accountNumber, new BigDecimal("100000"));
    }

    @AfterEach
    void 정리() {
        owner.sql("DROP TRIGGER IF EXISTS test_slow_journal_line ON journal_lines")
                .update();
        owner.sql("DROP FUNCTION IF EXISTS test_slow_journal_line()").update();
        TestAccounts.deleteAll(committedAccounts);
    }

    @Test
    void 풀_커넥션에_문장_실행_상한이_걸려_있다() {
        assertThat(jdbcClient.sql("SHOW statement_timeout").query(String.class).single())
                .isEqualTo("5s");
    }

    // 트랜잭션을 연 채 문장을 보내지 않으면(자바 코드가 멈춤) 트랜잭션 상한도 끊지 못한다. 그때는 DB 가 세션을 끊어 락을 푼다
    @Test
    void 풀_커넥션에_트랜잭션_중_유휴_상한이_걸려_있다() {
        assertThat(jdbcClient
                        .sql("SHOW idle_in_transaction_session_timeout")
                        .query(String.class)
                        .single())
                .isEqualTo("10s");
    }

    // 풀이 바닥나면 기본값(30초) 대신 상한(3초)만 기다리고 실패한다(응답은 500). 감싸는 예외는 첫 문장을 보내는 쪽에 따라 달라
    // 원인으로 확인한다
    @Test
    void 커넥션_풀이_바닥나면_상한만큼만_기다리고_실패한다() throws Exception {
        HikariDataSource pool = (HikariDataSource) dataSource;
        List<Connection> held = new ArrayList<>();
        try {
            for (int i = 0; i < pool.getMaximumPoolSize(); i++) {
                held.add(pool.getConnection());
            }
            long startedAt = System.nanoTime();

            assertThatThrownBy(() -> accountService.deposit(newKey(), accountNumber, new BigDecimal("1000")))
                    .rootCause()
                    .isInstanceOf(SQLTransientConnectionException.class);

            assertThat(Duration.ofNanos(System.nanoTime() - startedAt))
                    .isBetween(Duration.ofMillis(2500), Duration.ofSeconds(8));
        } finally {
            for (Connection connection : held) {
                connection.close();
            }
        }
    }

    @Test
    void 트랜잭션_기본_상한이_걸려_있다() {
        assertThat(((JpaTransactionManager) transactionManager).getDefaultTimeout())
                .isEqualTo(10);
    }

    @Test
    void 문장이_상한을_넘으면_실패하고_잔액_원장_멱등기록이_모두_롤백된다() {
        slowJournalLines(Duration.ofSeconds(8));
        IdempotencyKey key = newKey();
        long startedAt = System.nanoTime();

        // 서버의 statement_timeout 이 끊었다(JDBC 쪽 취소면 "user request" 가 된다)
        assertThatThrownBy(() -> accountService.withdraw(key, accountNumber, SLOW_AMOUNT))
                .isInstanceOf(QueryTimeoutException.class)
                .rootCause()
                .hasMessageContaining("statement timeout");

        // 상한(5초)에서 끊긴다. 트리거의 8초를 다 기다리지 않는다
        assertThat(Duration.ofNanos(System.nanoTime() - startedAt))
                .isBetween(Duration.ofMillis(4500), Duration.ofMillis(7500));
        assertRolledBack(key);
    }

    // 문장마다 마감까지 남은 시간(초 단위 내림, 최소 1초)을 JDBC 실행 상한으로 걸어, 문장이 5초 안이어도 마감에서 끊긴다
    // 기본값(10초)으로 재면 오래 걸려 2초짜리 트랜잭션 안에서 서비스를 부른다(서비스의 @Transactional 은 바깥 트랜잭션에 합류해 그 마감을 따른다)
    @Test
    void 트랜잭션이_상한을_넘으면_실패하고_잔액_원장_멱등기록이_모두_롤백된다() {
        slowJournalLines(Duration.ofMillis(1500));
        IdempotencyKey key = newKey();
        TransactionTemplate twoSeconds = new TransactionTemplate(transactionManager);
        twoSeconds.setTimeout(2);

        assertThatThrownBy(() -> twoSeconds.executeWithoutResult(
                        status -> accountService.withdraw(key, accountNumber, SLOW_AMOUNT)))
                .isInstanceOf(QueryTimeoutException.class)
                .rootCause()
                .hasMessageContaining("user request");

        assertRolledBack(key);
    }

    // 커밋할 때 Hibernate 가 보내는 원장 INSERT 는 마감이 이미 지났으면 보내기 전에 Hibernate 가 막는다
    // 전용 예외 타입이 없어 응답은 500 이다. 여기서는 롤백만 본다
    @Test
    void 커밋_전에_마감이_지나면_Hibernate가_막고_모두_롤백된다() {
        IdempotencyKey key = newKey();
        TransactionTemplate oneSecond = new TransactionTemplate(transactionManager);
        oneSecond.setTimeout(1);

        assertThatThrownBy(() -> oneSecond.executeWithoutResult(status -> {
                    accountService.withdraw(key, accountNumber, SLOW_AMOUNT);
                    pauseJava(Duration.ofMillis(1300));
                }))
                .isInstanceOf(JpaSystemException.class);

        assertRolledBack(key);
    }

    // 문장을 보내지 않고 자바 코드가 멈춘 상황(GC 등)을 흉내 낸다
    private static void pauseJava(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private void slowJournalLines(Duration delay) {
        owner.sql("CREATE FUNCTION test_slow_journal_line() RETURNS trigger LANGUAGE plpgsql AS $$"
                        + " BEGIN IF NEW.amount = " + SLOW_AMOUNT.toPlainString() + " THEN PERFORM pg_sleep("
                        + delay.toMillis() / 1000.0 + "); END IF; RETURN NEW; END $$")
                .update();
        owner.sql("CREATE TRIGGER test_slow_journal_line BEFORE INSERT ON journal_lines"
                        + " FOR EACH ROW EXECUTE FUNCTION test_slow_journal_line()")
                .update();
    }

    private void assertRolledBack(IdempotencyKey key) {
        assertThat(jdbcClient
                        .sql("SELECT balance FROM accounts WHERE account_number = :no")
                        .param("no", accountNumber)
                        .query(BigDecimal.class)
                        .single())
                .isEqualByComparingTo("100000");
        assertThat(jdbcClient
                        .sql("SELECT count(*) FROM journal_lines l JOIN accounts a ON a.id = l.account_id"
                                + " WHERE a.account_number = :no AND l.amount = :amount")
                        .param("no", accountNumber)
                        .param("amount", SLOW_AMOUNT)
                        .query(Long.class)
                        .single())
                .isZero();
        assertThat(jdbcClient
                        .sql("SELECT count(*) FROM idempotency_records WHERE idempotency_key = :key")
                        .param("key", key.value())
                        .query(Long.class)
                        .single())
                .isZero();
    }
}

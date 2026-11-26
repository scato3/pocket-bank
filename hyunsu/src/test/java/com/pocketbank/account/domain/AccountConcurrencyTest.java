package com.pocketbank.account.domain;

import static org.assertj.core.api.Assertions.assertThat;

import com.pocketbank.CommittedAccounts;
import com.pocketbank.TestcontainersConfiguration;
import com.pocketbank.shared.BusinessException;
import com.pocketbank.shared.ErrorCode;
import java.math.BigDecimal;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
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

// 요청을 하나씩 보내는 테스트로는 락 버그가 드러나지 않는다. 같은 계좌에 동시에 보내고 불변식(성공 건수·잔액·대사)을 본다
// 테스트 트랜잭션을 끈다. 켜 두면 준비한 계좌·입금이 커밋되지 않아 다른 스레드에서 보이지 않는다. 그래서 만든 데이터는 직접 지운다
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({
    TestcontainersConfiguration.class,
    AccountService.class,
    LedgerReconciliation.class,
    AccountConcurrencyTest.ClockConfig.class
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
// 락 대기 상한(lock_timeout)이 아직 없어 락이 안 풀리면 영원히 기다린다. 그때 테스트가 멈추지 않고 실패하게 한다
@Timeout(60)
class AccountConcurrencyTest {

    // Hikari 기본 풀(10개)보다 적게 둔다. 모든 요청이 커넥션 대기열이 아니라 DB 행 락에서 경합하게 한다
    private static final int REQUESTS = 8;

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
    JdbcClient jdbcClient;

    @Autowired
    PlatformTransactionManager transactionManager;

    String accountNumber;

    @AfterEach
    void 커밋된_계좌_지우기() {
        if (accountNumber != null) {
            CommittedAccounts.delete(jdbcClient, transactionManager, accountNumber);
        }
    }

    @Test
    void 잔액_만원에_만원_출금을_동시에_보내면_한_건만_성공한다() throws Exception {
        accountNumber = accountService.open("홍길동").accountNumber();
        accountService.deposit(accountNumber, new BigDecimal("10000"));
        AtomicInteger success = new AtomicInteger();
        AtomicInteger insufficient = new AtomicInteger();

        List<Throwable> unexpected = runConcurrently(() -> {
            try {
                accountService.withdraw(accountNumber, new BigDecimal("10000"));
                success.incrementAndGet();
            } catch (BusinessException e) {
                if (e.errorCode() != ErrorCode.INSUFFICIENT_BALANCE) {
                    throw e;
                }
                insufficient.incrementAndGet();
            }
        });

        assertThat(unexpected).isEmpty();
        assertThat(success.get()).isEqualTo(1);
        assertThat(insufficient.get()).isEqualTo(REQUESTS - 1);
        assertThat(balance()).isEqualTo("0");
        assertThat(entryCount("WITHDRAWAL")).isEqualTo(1L);
        assertThat(ledgerReconciliation.findAccountsWithBalanceMismatch()).doesNotContain(accountNumber);
    }

    @Test
    void 동시에_입금해도_모든_금액이_잔액에_남는다() throws Exception {
        accountNumber = accountService.open("홍길동").accountNumber();

        List<Throwable> unexpected =
                runConcurrently(() -> accountService.deposit(accountNumber, new BigDecimal("1000")));

        assertThat(unexpected).isEmpty();
        assertThat(balance()).isEqualTo(String.valueOf(1000 * REQUESTS));
        assertThat(entryCount("DEPOSIT")).isEqualTo(REQUESTS);
        assertThat(ledgerReconciliation.findAccountsWithBalanceMismatch()).doesNotContain(accountNumber);
    }

    // 모든 요청을 준비시킨 뒤 한 번에 출발시킨다. 요청 안에서 난 예외를 모아 돌려준다
    private List<Throwable> runConcurrently(Runnable request) throws InterruptedException {
        ConcurrentLinkedQueue<Throwable> errors = new ConcurrentLinkedQueue<>();
        CountDownLatch ready = new CountDownLatch(REQUESTS);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(REQUESTS);
        ExecutorService pool = Executors.newFixedThreadPool(REQUESTS);
        try {
            for (int i = 0; i < REQUESTS; i++) {
                pool.submit(() -> {
                    ready.countDown();
                    try {
                        start.await();
                        request.run();
                    } catch (Throwable e) {
                        errors.add(e);
                    } finally {
                        done.countDown();
                    }
                });
            }
            ready.await();
            start.countDown();
            assertThat(done.await(30, TimeUnit.SECONDS)).as("모든 요청이 끝남").isTrue();
        } finally {
            // close() 는 작업이 끝날 때까지 기다려, 락 대기에 걸린 요청이 있으면 테스트가 멈춘다
            pool.shutdownNow();
        }
        return List.copyOf(errors);
    }

    private String balance() {
        return jdbcClient
                .sql("SELECT balance::text FROM accounts WHERE account_number = :no")
                .param("no", accountNumber)
                .query(String.class)
                .single();
    }

    private long entryCount(String entryType) {
        return jdbcClient
                .sql("SELECT COUNT(*) FROM journal_entries e JOIN journal_lines l ON l.journal_entry_id = e.id"
                        + " WHERE e.entry_type = :type"
                        + " AND l.account_id = (SELECT id FROM accounts WHERE account_number = :no)")
                .param("type", entryType)
                .param("no", accountNumber)
                .query(Long.class)
                .single();
    }
}

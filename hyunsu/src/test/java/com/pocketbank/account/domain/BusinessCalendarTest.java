package com.pocketbank.account.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.pocketbank.TestAccounts;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

// 실제로 커밋하는 트랜잭션 둘을 겹친다. 전환 UPDATE 는 같은 값으로 바꿔 다른 테스트에 흔적을 남기지 않는다
@DataJpaTest
@Import(AccountDomainTestConfig.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Timeout(30)
class BusinessCalendarTest {

    @Autowired
    BusinessCalendar businessCalendar;

    @Autowired
    PlatformTransactionManager transactionManager;

    @Autowired
    JdbcClient jdbcClient;

    @Autowired
    AccountService accountService;

    final List<String> accounts = new ArrayList<>();

    @AfterEach
    void 커밋된_계좌_지우기() {
        TestAccounts.deleteAll(accounts);
    }

    @Test
    void 현재_영업일을_돌려준다() {
        LocalDate expected = jdbcClient
                .sql("SELECT business_date FROM business_day")
                .query(LocalDate.class)
                .single();

        assertThat(inTransaction(() -> businessCalendar.lockCurrentBusinessDate()))
                .isEqualTo(expected);
    }

    @Test
    void 영업일을_읽은_거래가_끝나기_전에는_전환이_기다리고_다른_거래는_기다리지_않는다() throws Exception {
        CompletableFuture<Integer> readerPid = new CompletableFuture<>();
        CountDownLatch finish = new CountDownLatch(1);
        CompletableFuture<Void> reader = CompletableFuture.runAsync(() -> inTransaction(() -> {
            businessCalendar.lockCurrentBusinessDate();
            readerPid.complete(backendPid());
            awaitLatch(finish);
            return null;
        }));
        int pid = readerPid.get(10, TimeUnit.SECONDS);

        assertThat(CompletableFuture.supplyAsync(() -> inTransaction(() -> businessCalendar.lockCurrentBusinessDate()))
                        .get(5, TimeUnit.SECONDS))
                .as("다른 거래도 영업일을 읽는다")
                .isNotNull();

        CompletableFuture<Integer> switchUpdate = CompletableFuture.supplyAsync(() -> inTransaction(() -> jdbcClient
                .sql("UPDATE business_day SET business_date = business_date")
                .update()));
        awaitBlockedBy(pid);
        assertThat(switchUpdate).isNotDone();

        finish.countDown();
        reader.get(10, TimeUnit.SECONDS);
        assertThat(switchUpdate.get(10, TimeUnit.SECONDS)).isEqualTo(1);
    }

    @Test
    void 입금_거래가_커밋되기_전에는_영업일_전환이_기다린다() throws Exception {
        String account = AccountFixtures.open(accountService);
        accounts.add(account);
        CompletableFuture<Integer> depositPid = new CompletableFuture<>();
        CountDownLatch finish = new CountDownLatch(1);
        CompletableFuture<Void> deposit = CompletableFuture.runAsync(() -> inTransaction(() -> {
            AccountFixtures.deposit(accountService, account, "1000");
            depositPid.complete(backendPid());
            awaitLatch(finish);
            return null;
        }));
        int pid = depositPid.get(10, TimeUnit.SECONDS);

        CompletableFuture<Integer> switchUpdate = CompletableFuture.supplyAsync(() -> inTransaction(() -> jdbcClient
                .sql("UPDATE business_day SET business_date = business_date")
                .update()));
        awaitBlockedBy(pid);

        finish.countDown();
        deposit.get(10, TimeUnit.SECONDS);
        assertThat(switchUpdate.get(10, TimeUnit.SECONDS)).isEqualTo(1);
    }

    private <T> T inTransaction(Supplier<T> work) {
        return new TransactionTemplate(transactionManager).execute(status -> work.get());
    }

    private int backendPid() {
        return jdbcClient.sql("SELECT pg_backend_pid()").query(Integer.class).single();
    }

    // 전환 UPDATE 가 읽은 거래의 잠금에 실제로 막혔는지 DB 에서 확인한다
    private void awaitBlockedBy(int pid) {
        await("전환 UPDATE 가 영업일을 읽은 거래의 잠금을 기다림")
                .atMost(Duration.ofSeconds(5))
                .until(() -> jdbcClient
                                .sql("SELECT COUNT(*) FROM pg_stat_activity WHERE :pid = ANY(pg_blocking_pids(pid))")
                                .param("pid", pid)
                                .query(Long.class)
                                .single()
                        > 0);
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}

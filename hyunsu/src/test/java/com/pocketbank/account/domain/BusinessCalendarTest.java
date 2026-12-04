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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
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

// 실제로 커밋하는 트랜잭션을 겹친다. 전환은 실제 advanceTo 를 부르고 롤백해 다른 테스트에 흔적을 남기지 않는다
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

        CompletableFuture<Boolean> switchUpdate = CompletableFuture.supplyAsync(this::switchToNextDayAndRollBack);
        awaitBlockedBy(pid);
        assertThat(switchUpdate).isNotDone();

        finish.countDown();
        reader.get(10, TimeUnit.SECONDS);
        assertThat(switchUpdate.get(10, TimeUnit.SECONDS)).isTrue();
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

        CompletableFuture<Boolean> switchUpdate = CompletableFuture.supplyAsync(this::switchToNextDayAndRollBack);
        awaitBlockedBy(pid);

        finish.countDown();
        deposit.get(10, TimeUnit.SECONDS);
        assertThat(switchUpdate.get(10, TimeUnit.SECONDS)).isTrue();
    }

    // 앱 밖에서 SQL 로 전표를 넣어도 DB 트리거가 영업일을 잠가, 넣은 트랜잭션이 끝날 때까지 전환이 기다린다
    @Test
    void SQL로_전표를_넣은_거래가_끝나기_전에는_영업일_전환이_기다린다() throws Exception {
        CompletableFuture<Integer> insertPid = new CompletableFuture<>();
        CountDownLatch finish = new CountDownLatch(1);
        CompletableFuture<Void> insert = CompletableFuture.runAsync(
                () -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                    jdbcClient
                            .sql("INSERT INTO journal_entries (entry_type, posted_at, accounting_date)"
                                    + " VALUES ('DEPOSIT', now(), (SELECT business_date FROM business_day))")
                            .update();
                    insertPid.complete(backendPid());
                    awaitLatch(finish);
                    status.setRollbackOnly();
                }));
        int pid = insertPid.get(10, TimeUnit.SECONDS);

        CompletableFuture<Boolean> switchUpdate = CompletableFuture.supplyAsync(this::switchToNextDayAndRollBack);
        awaitBlockedBy(pid);

        finish.countDown();
        insert.get(10, TimeUnit.SECONDS);
        assertThat(switchUpdate.get(10, TimeUnit.SECONDS)).isTrue();
    }

    // 공유 잠금이 늘 하나 이상 걸려 있어도, 기다리던 전환 UPDATE 가 잠금 대기 상한(lock_timeout 3초) 안에 잡는지 본다
    @Test
    void 거래가_끊이지_않고_겹쳐도_전환은_잠금_대기_상한_안에_끝난다() throws Exception {
        AtomicBoolean running = new AtomicBoolean(true);
        List<AtomicInteger> rounds = new ArrayList<>();
        List<CompletableFuture<Void>> readers = new ArrayList<>();
        // 공용 풀은 코어 수에 따라 동시에 4개가 돌지 않을 수 있어 전용 풀을 쓴다
        ExecutorService pool = Executors.newFixedThreadPool(4);
        for (int i = 0; i < 4; i++) {
            long offset = i * 75L;
            AtomicInteger count = new AtomicInteger();
            rounds.add(count);
            readers.add(CompletableFuture.runAsync(
                    () -> {
                        pause(offset);
                        while (running.get()) {
                            inTransaction(() -> {
                                businessCalendar.lockCurrentBusinessDate();
                                pause(300);
                                return null;
                            });
                            count.incrementAndGet();
                        }
                    },
                    pool));
        }
        pause(500);

        long started = System.nanoTime();
        boolean switched = switchToNextDayAndRollBack();
        Duration waited = Duration.ofNanos(System.nanoTime() - started);

        running.set(false);
        CompletableFuture.allOf(readers.toArray(CompletableFuture[]::new)).get(10, TimeUnit.SECONDS);
        pool.shutdown();
        assertThat(rounds).as("네 거래가 모두 여러 번 돌며 겹쳤다").allSatisfy(count -> assertThat(count.get())
                .isGreaterThanOrEqualTo(2));
        assertThat(switched).isTrue();
        assertThat(waited).isLessThan(Duration.ofSeconds(3));
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private boolean switchToNextDayAndRollBack() {
        return new TransactionTemplate(transactionManager).execute(status -> {
            LocalDate current = jdbcClient
                    .sql("SELECT business_date FROM business_day")
                    .query(LocalDate.class)
                    .single();
            boolean moved = businessCalendar.advanceTo(current.plusDays(1));
            status.setRollbackOnly();
            return moved;
        });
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

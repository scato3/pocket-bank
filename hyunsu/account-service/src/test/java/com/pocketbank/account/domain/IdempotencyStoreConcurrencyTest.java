package com.pocketbank.account.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.pocketbank.TestAccounts;
import com.pocketbank.TestIdempotencyKeys;
import com.pocketbank.TestcontainersConfiguration;
import com.pocketbank.account.TransactionResult;
import com.pocketbank.account.domain.IdempotencyStore.Scope;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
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

// 같은 키 동시 요청: 뒤 요청은 앞 트랜잭션을 기다렸다가, 앞이 커밋했으면 그 결과를 받고 롤백했으면 새로 선점한다
// 실제로 커밋해야 다른 트랜잭션에 보여 테스트 트랜잭션을 끈다
@DataJpaTest
@Import(AccountDomainTestConfig.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Timeout(30)
class IdempotencyStoreConcurrencyTest {

    private static final Deposit REQUEST = new Deposit("100-0000000001", "1000");

    @Autowired
    IdempotencyStore idempotencyStore;

    @Autowired
    AccountService accountService;

    // 결과의 거래번호는 원장 전표를 가리켜야 해서(FK) 실제로 커밋한 입금의 결과를 쓴다
    String account;
    TransactionResult result;

    @Autowired
    PlatformTransactionManager transactionManager;

    @Autowired
    JdbcClient jdbcClient;

    final List<String> usedKeys = new ArrayList<>();

    @BeforeEach
    void 커밋된_입금_만들기() {
        account = AccountFixtures.open(accountService);
        result = accountService.deposit(TestIdempotencyKeys.newKey(), account, new BigDecimal("1000"));
    }

    // 앱 계정은 멱등 기록을 지울 수 없어 소유자로 접속해 지운다. 기록이 전표를 가리키므로 기록을 먼저 지운다
    @AfterEach
    void 커밋된_기록_지우기() {
        JdbcClient owner = JdbcClient.create(TestcontainersConfiguration.ownerDataSource());
        usedKeys.forEach(key -> owner.sql("DELETE FROM idempotency_records WHERE idempotency_key = :key")
                .param("key", key)
                .update());
        TestAccounts.deleteAll(List.of(account));
    }

    @Test
    void 앞_요청이_커밋하면_기다리던_같은_키_요청은_그_결과를_받는다() throws Exception {
        String key = trackedKey();
        CompletableFuture<Integer> firstPid = new CompletableFuture<>();
        CountDownLatch finish = new CountDownLatch(1);

        CompletableFuture<Void> first = CompletableFuture.runAsync(() -> inTransaction(() -> {
            assertThat(idempotencyStore.claim(Scope.DEPOSIT, key, REQUEST)).isEmpty();
            firstPid.complete(backendPid());
            awaitLatch(finish);
            idempotencyStore.complete(Scope.DEPOSIT, key, result);
        }));
        int pid = firstPid.get(10, TimeUnit.SECONDS);
        CompletableFuture<Optional<TransactionResult>> second = CompletableFuture.supplyAsync(
                () -> inTransaction(() -> idempotencyStore.claim(Scope.DEPOSIT, key, REQUEST)));

        awaitBlockedBy(pid);
        finish.countDown();

        first.get(10, TimeUnit.SECONDS);
        assertThat(second.get(10, TimeUnit.SECONDS)).contains(result);
    }

    @Test
    void 앞_요청이_롤백하면_기다리던_같은_키_요청이_새로_선점한다() throws Exception {
        String key = trackedKey();
        CompletableFuture<Integer> firstPid = new CompletableFuture<>();
        CountDownLatch finish = new CountDownLatch(1);

        CompletableFuture<Void> first = CompletableFuture.runAsync(
                () -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                    assertThat(idempotencyStore.claim(Scope.DEPOSIT, key, REQUEST))
                            .isEmpty();
                    firstPid.complete(backendPid());
                    awaitLatch(finish);
                    status.setRollbackOnly();
                }));
        int pid = firstPid.get(10, TimeUnit.SECONDS);
        CompletableFuture<Optional<TransactionResult>> second =
                CompletableFuture.supplyAsync(() -> inTransaction(() -> {
                    Optional<TransactionResult> claim = idempotencyStore.claim(Scope.DEPOSIT, key, REQUEST);
                    idempotencyStore.complete(Scope.DEPOSIT, key, result);
                    return claim;
                }));

        awaitBlockedBy(pid);
        finish.countDown();

        first.get(10, TimeUnit.SECONDS);
        assertThat(second.get(10, TimeUnit.SECONDS)).isEmpty();
    }

    private String trackedKey() {
        String key = "concurrency-" + UUID.randomUUID();
        usedKeys.add(key);
        return key;
    }

    private <T> T inTransaction(Supplier<T> work) {
        return new TransactionTemplate(transactionManager).execute(status -> work.get());
    }

    private void inTransaction(Runnable work) {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> work.run());
    }

    private int backendPid() {
        return jdbcClient.sql("SELECT pg_backend_pid()").query(Integer.class).single();
    }

    // 뒤 요청이 앞 트랜잭션의 락에 실제로 막혔는지 DB 에서 확인한다
    // 시간만 기다리고 "안 끝났다"를 보면 뒤 요청이 아직 DB 에 닿지 않았을 때도 통과한다
    private void awaitBlockedBy(int pid) {
        await("뒤 요청이 앞 트랜잭션의 락을 기다림")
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

    private record Deposit(String accountNumber, String amount) {}
}

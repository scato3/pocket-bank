package com.pocketbank.account.domain;

import static org.assertj.core.api.Assertions.assertThat;

import com.pocketbank.TestAccounts;
import com.pocketbank.TestIdempotencyKeys;
import com.pocketbank.TestcontainersConfiguration;
import com.pocketbank.account.TransactionResult;
import com.pocketbank.account.domain.IdempotencyStore.Scope;
import java.math.BigDecimal;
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

// 같은 키로 두 요청이 동시에 올 때(레슨 9 사용자 결정): 뒤 요청은 앞 트랜잭션이 끝날 때까지 기다렸다가
// 앞이 커밋했으면 그 결과를, 롤백했으면(업무 오류) 자기가 새로 선점한다. 실제로 커밋해야 보여 테스트 트랜잭션을 끈다
@DataJpaTest
@Import(AccountDomainTestConfig.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Timeout(30)
class IdempotencyStoreConcurrencyTest {

    @Autowired
    IdempotencyStore idempotencyStore;

    @Autowired
    AccountService accountService;

    // 결과의 거래번호는 원장 전표를 가리켜야 해서(FK) 실제로 커밋한 입금의 결과를 쓴다
    String account;
    TransactionResult result;

    @Autowired
    PlatformTransactionManager transactionManager;

    final List<String> usedKeys = new ArrayList<>();

    @BeforeEach
    void 커밋된_입금_만들기() {
        account = accountService.open("홍길동").accountNumber();
        result = accountService.deposit(TestIdempotencyKeys.newKey(), account, new BigDecimal("1000"));
    }

    // 앱 계정은 멱등 기록을 지울 수 없어(V13) 소유자 접속으로 지운다. 기록이 전표를 가리키므로(V14) 기록을 먼저 지운다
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
        String key = newKey();
        CountDownLatch claimed = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);

        CompletableFuture<Void> first = CompletableFuture.runAsync(() -> inTransaction(() -> {
            assertThat(idempotencyStore.claim(Scope.DEPOSIT, key, new Deposit("100-0000000001", "1000")))
                    .isEmpty();
            claimed.countDown();
            await(finish);
            idempotencyStore.complete(Scope.DEPOSIT, key, result);
        }));
        assertThat(claimed.await(10, TimeUnit.SECONDS)).as("앞 요청이 선점함").isTrue();
        CompletableFuture<Optional<TransactionResult>> second = CompletableFuture.supplyAsync(() ->
                inTransaction(() -> idempotencyStore.claim(Scope.DEPOSIT, key, new Deposit("100-0000000001", "1000"))));

        // 뒤 요청은 앞 트랜잭션이 끝나기 전에는 돌아오지 않는다(같은 키 INSERT 가 기다린다)
        Thread.sleep(500);
        assertThat(second).isNotDone();
        finish.countDown();

        first.get(10, TimeUnit.SECONDS);
        assertThat(second.get(10, TimeUnit.SECONDS)).contains(result);
    }

    @Test
    void 앞_요청이_롤백하면_기다리던_같은_키_요청이_새로_선점한다() throws Exception {
        // 업무 오류로 끝난 요청은 기록도 남지 않는다(사용자 결정: 실패는 저장하지 않고 다시 처리)
        String key = newKey();
        CountDownLatch claimed = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);

        CompletableFuture<Void> first = CompletableFuture.runAsync(
                () -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                    assertThat(idempotencyStore.claim(Scope.DEPOSIT, key, new Deposit("100-0000000001", "1000")))
                            .isEmpty();
                    claimed.countDown();
                    await(finish);
                    status.setRollbackOnly();
                }));
        assertThat(claimed.await(10, TimeUnit.SECONDS)).as("앞 요청이 선점함").isTrue();
        CompletableFuture<Optional<TransactionResult>> second =
                CompletableFuture.supplyAsync(() -> inTransaction(() -> {
                    Optional<TransactionResult> claim =
                            idempotencyStore.claim(Scope.DEPOSIT, key, new Deposit("100-0000000001", "1000"));
                    idempotencyStore.complete(Scope.DEPOSIT, key, result);
                    return claim;
                }));

        Thread.sleep(500);
        assertThat(second).isNotDone();
        finish.countDown();

        first.get(10, TimeUnit.SECONDS);
        assertThat(second.get(10, TimeUnit.SECONDS)).isEmpty();
    }

    private String newKey() {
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

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    // 테스트용 요청 내용. 실제 작업별 record 는 서비스에 둔다(③)
    private record Deposit(String accountNumber, String amount) {}
}

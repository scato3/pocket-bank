package com.pocketbank.account.domain;

import static com.pocketbank.TestAccounts.balanceOf;
import static com.pocketbank.TestAccounts.idOf;
import static com.pocketbank.TestAccounts.lastTransactionOf;
import static com.pocketbank.TestAccounts.ledgerLineCount;
import static com.pocketbank.TestAccounts.statusOf;
import static com.pocketbank.TestIdempotencyKeys.newKey;
import static com.pocketbank.account.domain.AccountFixtures.deposit;
import static com.pocketbank.account.domain.AccountFixtures.open;
import static com.pocketbank.shared.BusinessErrorAssertions.assertRejected;
import static com.pocketbank.shared.BusinessErrorAssertions.rejectedWith;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.pocketbank.TestAccounts;
import com.pocketbank.account.IdempotencyKey;
import com.pocketbank.account.InterbankTransferOutcome;
import com.pocketbank.account.TransactionResult;
import com.pocketbank.shared.BusinessException;
import com.pocketbank.shared.ErrorCode;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

// 같은 계좌에 동시에 요청을 보내고 불변식(성공 건수·잔액·대사)을 본다
// 준비한 데이터가 다른 스레드에 보이도록 테스트 트랜잭션을 끈다. 커밋되므로 만든 데이터는 직접 지운다
@DataJpaTest
@Import(AccountDomainTestConfig.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
// lock_timeout 설정이 빠지면 락 대기가 끝나지 않는다. 그때 테스트가 멈추지 않고 실패하게 한다
@Timeout(60)
class AccountConcurrencyTest {

    // Hikari 기본 풀(10개)보다 적게 둔다. 모든 요청이 커넥션 대기열이 아니라 DB 행 락에서 경합하게 한다
    private static final int REQUESTS = 8;

    @Autowired
    AccountService accountService;

    @Autowired
    InterbankTransferService interbankTransferService;

    @Autowired
    LedgerReconciliation ledgerReconciliation;

    @Autowired
    JdbcClient jdbcClient;

    @Autowired
    PlatformTransactionManager transactionManager;

    String accountNumber;
    String otherAccountNumber;

    // 커밋된 데이터라 테스트가 실패해도 @AfterEach 에서 원장과 함께 지운다(공유 컨테이너)
    final List<String> committedAccounts = new ArrayList<>();

    @AfterEach
    void 커밋된_계좌_지우기() {
        TestAccounts.deleteAll(committedAccounts);
    }

    @Test
    void 잔액_만원에_만원_출금을_동시에_보내면_한_건만_성공한다() throws Exception {
        accountNumber = openCommitted();
        deposit(accountService, accountNumber, "10000");
        AtomicInteger success = new AtomicInteger();
        AtomicInteger insufficient = new AtomicInteger();

        List<Throwable> unexpected = runConcurrently(() -> {
            try {
                accountService.withdraw(newKey(), accountNumber, new BigDecimal("10000"));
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
        assertThat(ledgerReconciliation.findMismatchedAccountIds()).doesNotContain(idOf(jdbcClient, accountNumber));
    }

    @Test
    void 동시에_입금해도_모든_금액이_잔액에_남는다() throws Exception {
        accountNumber = openCommitted();

        List<Throwable> unexpected =
                runConcurrently(() -> accountService.deposit(newKey(), accountNumber, new BigDecimal("1000")));

        assertThat(unexpected).isEmpty();
        assertThat(balance()).isEqualTo(String.valueOf(1000 * REQUESTS));
        assertThat(entryCount("DEPOSIT")).isEqualTo(REQUESTS);
        assertThat(ledgerReconciliation.findMismatchedAccountIds()).doesNotContain(idOf(jdbcClient, accountNumber));
    }

    @Test
    void 풀_커넥션에_락_대기_상한이_걸려_있다() {
        assertThat(jdbcClient.sql("SHOW lock_timeout").query(String.class).single())
                .isEqualTo("3s");
    }

    @Test
    void 다른_거래가_계좌를_오래_잠그고_있으면_상한만큼만_기다리고_실패한다() throws Exception {
        accountNumber = openCommitted();
        deposit(accountService, accountNumber, "1000");
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = Thread.ofPlatform()
                .start(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                    jdbcClient
                            .sql("SELECT id FROM accounts WHERE account_number = :no FOR UPDATE")
                            .param("no", accountNumber)
                            .query(Long.class)
                            .single();
                    locked.countDown();
                    try {
                        // 상한이 없으면 출금이 이 10초를 다 기다린 뒤 성공한다
                        release.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }));
        try {
            assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
            long startedAt = System.nanoTime();

            assertThatThrownBy(() -> accountService.withdraw(newKey(), accountNumber, new BigDecimal("100")))
                    .isInstanceOf(CannotAcquireLockException.class);

            // 바로 실패(NOWAIT 등)도 아니고 끝없이 기다리지도 않는다. 상한(3초)만큼 기다린 뒤 실패한다
            assertThat(Duration.ofNanos(System.nanoTime() - startedAt))
                    .isBetween(Duration.ofMillis(2500), Duration.ofSeconds(8));
        } finally {
            release.countDown();
            holder.join();
        }
        assertThat(balance()).isEqualTo("1000");
        assertThat(entryCount("WITHDRAWAL")).isZero();
    }

    @Test
    @Timeout(120)
    void 양방향_이체_100건을_동시에_보내도_데드락_없이_합계가_그대로다() throws Exception {
        accountNumber = openCommitted();
        otherAccountNumber = openCommitted();
        deposit(accountService, accountNumber, "10000");
        deposit(accountService, otherAccountNumber, "10000");
        int transfers = 100;

        List<Throwable> errors = runConcurrently(transfers, Duration.ofSeconds(90), i -> {
            String from = i % 2 == 0 ? accountNumber : otherAccountNumber;
            String to = i % 2 == 0 ? otherAccountNumber : accountNumber;
            accountService.transfer(newKey(), from, to, new BigDecimal("100"));
        });

        assertThat(errors).extracting(AccountConcurrencyTest::describe).isEmpty();
        assertThat(balance()).isEqualTo("10000");
        assertThat(balanceOf(jdbcClient, otherAccountNumber)).isEqualTo("10000");
        assertThat(entryCount("TRANSFER")).isEqualTo(transfers);
        assertThat(ledgerReconciliation.findMismatchedAccountIds())
                .doesNotContain(idOf(jdbcClient, accountNumber), idOf(jdbcClient, otherAccountNumber));
    }

    @Test
    void 해지와_입금이_동시에_와도_입금이_사라지거나_해지_계좌에_돈이_남지_않는다() throws Exception {
        // 끼어드는 순간이 짧아 여러 계좌로 되풀이한다
        for (int round = 0; round < 30; round++) {
            String number = openCommitted();

            List<Throwable> errors = runConcurrently(2, Duration.ofSeconds(30), i -> {
                if (i == 0) {
                    accountService.close(number);
                } else {
                    accountService.deposit(newKey(), number, new BigDecimal("1000"));
                }
            });

            assertThat(errors)
                    .as("%d번째 계좌 오류", round)
                    .singleElement()
                    .satisfies(rejectedWith(ErrorCode.ACCOUNT_CLOSED, ErrorCode.ACCOUNT_BALANCE_REMAINING));
            long lines = ledgerLineCount(jdbcClient, number);
            assertThat(balanceOf(jdbcClient, number))
                    .as("%d번째 계좌 잔액(원장 줄 %d개)", round, lines)
                    .isEqualTo(lines == 0 ? "0" : "1000");
            assertThat(statusOf(jdbcClient, number))
                    .as("%d번째 계좌 상태", round)
                    .isEqualTo(lines == 0 ? "CLOSED" : "ACTIVE");
            assertThat(ledgerReconciliation.findMismatchedAccountIds()).doesNotContain(idOf(jdbcClient, number));
        }
    }

    @Test
    void 동시에_이체해도_하루_한도를_넘지_않는다() throws Exception {
        // 한도 500만 원(application.yml)
        accountNumber = openCommitted();
        otherAccountNumber = openCommitted();
        deposit(accountService, accountNumber, "10000000");

        List<Throwable> errors = runConcurrently(
                () -> accountService.transfer(newKey(), accountNumber, otherAccountNumber, new BigDecimal("1000000")));

        assertThat(errors).hasSize(REQUESTS - 5).allSatisfy(rejectedWith(ErrorCode.DAILY_TRANSFER_LIMIT_EXCEEDED));
        assertThat(balance()).isEqualTo("5000000");
        assertThat(balanceOf(jdbcClient, otherAccountNumber)).isEqualTo("5000000");
    }

    @Test
    void 같은_키로_출금을_동시에_보내도_한_번만_출금되고_모두_같은_결과를_받는다() throws Exception {
        accountNumber = openCommitted();
        deposit(accountService, accountNumber, "10000");
        IdempotencyKey key = newKey();
        ConcurrentLinkedQueue<TransactionResult> results = new ConcurrentLinkedQueue<>();

        List<Throwable> errors =
                runConcurrently(() -> results.add(accountService.withdraw(key, accountNumber, new BigDecimal("3000"))));

        assertThat(errors).isEmpty();
        assertThat(results)
                .hasSize(REQUESTS)
                .allSatisfy(result -> assertThat(result.account().balance()).isEqualByComparingTo("7000"));
        assertThat(balance()).isEqualTo("7000");
        assertThat(entryCount("WITHDRAWAL")).isEqualTo(1L);
    }

    @Test
    void 업무_오류로_끝난_요청은_같은_키로_다시_보내면_새로_처리된다() {
        accountNumber = openCommitted();
        IdempotencyKey key = newKey();

        assertRejected(
                () -> accountService.withdraw(key, accountNumber, new BigDecimal("3000")),
                ErrorCode.INSUFFICIENT_BALANCE);
        deposit(accountService, accountNumber, "10000");

        assertThat(accountService
                        .withdraw(key, accountNumber, new BigDecimal("3000"))
                        .account()
                        .balance())
                .isEqualByComparingTo("7000");
        assertThat(balance()).isEqualTo("7000");
    }

    @Test
    void 같은_거래를_동시에_여러_번_취소해도_한_번만_취소된다() throws Exception {
        // 원전표를 잠그지 않으면 뒤 요청이 옛 POSTED 를 읽고 진행해 INSUFFICIENT_BALANCE 로 끝난다
        accountNumber = openCommitted();
        deposit(accountService, accountNumber, "10000");
        UUID depositId = lastTransactionOf(jdbcClient, accountNumber);
        AtomicInteger success = new AtomicInteger();

        List<Throwable> errors = runConcurrently(() -> {
            accountService.cancel(newKey(), accountNumber, depositId);
            success.incrementAndGet();
        });

        assertThat(errors).as("거절 사유").hasSize(REQUESTS - 1).allSatisfy(e -> assertThat(e)
                .as(describe(e))
                .satisfies(rejectedWith(ErrorCode.TRANSACTION_ALREADY_CANCELED)));
        assertThat(success.get()).isEqualTo(1);
        assertThat(balance()).isEqualTo("0");
        assertThat(entryCount("REVERSAL")).isEqualTo(1L);
        assertThat(ledgerReconciliation.findMismatchedAccountIds()).doesNotContain(idOf(jdbcClient, accountNumber));
    }

    @Test
    void 출금을_동시에_여러_번_취소해도_한_번만_돌려받는다() throws Exception {
        accountNumber = openCommitted();
        deposit(accountService, accountNumber, "10000");
        accountService.withdraw(newKey(), accountNumber, new BigDecimal("3000"));
        UUID withdrawalId = lastTransactionOf(jdbcClient, accountNumber);

        List<Throwable> errors = runConcurrently(() -> accountService.cancel(newKey(), accountNumber, withdrawalId));

        assertThat(errors).as("거절 사유").hasSize(REQUESTS - 1).allSatisfy(e -> assertThat(e)
                .as(describe(e))
                .satisfies(rejectedWith(ErrorCode.TRANSACTION_ALREADY_CANCELED)));
        assertThat(balance()).isEqualTo("10000");
        assertThat(entryCount("REVERSAL")).isEqualTo(1L);
    }

    @Test
    void 이체_취소와_받은_계좌_입금이_동시에_와도_입금이_사라지지_않는다() throws Exception {
        // 계좌를 락 없이 먼저 읽으면 잠근 뒤에도 오래된 잔액으로 덮어써 입금이 사라진다(lock-first-query)
        // 끼어드는 순간이 짧아 여러 쌍으로 되풀이한다
        for (int round = 0; round < 20; round++) {
            String sender = openCommitted();
            String receiver = openCommitted();
            deposit(accountService, sender, "1000");
            accountService.transfer(newKey(), sender, receiver, new BigDecimal("200"));
            UUID transferId = lastTransactionOf(jdbcClient, sender);

            List<Throwable> errors = runConcurrently(2, Duration.ofSeconds(30), i -> {
                if (i == 0) {
                    accountService.cancel(newKey(), sender, transferId);
                } else {
                    accountService.deposit(newKey(), receiver, new BigDecimal("1000"));
                }
            });

            assertThat(errors).as("%d번째 오류", round).isEmpty();
            assertThat(balanceOf(jdbcClient, sender)).as("%d번째 보낸 계좌", round).isEqualTo("1000");
            assertThat(balanceOf(jdbcClient, receiver)).as("%d번째 받은 계좌", round).isEqualTo("1000");
            assertThat(ledgerReconciliation.findMismatchedAccountIds())
                    .doesNotContain(idOf(jdbcClient, sender), idOf(jdbcClient, receiver));
        }
    }

    // 데드락(40P01)과 락 대기 초과(55P03)가 같은 예외 클래스라 SQLState 를 함께 보여 준다
    private static String describe(Throwable e) {
        String sqlState =
                NestedExceptionUtils.getMostSpecificCause(e) instanceof SQLException sql ? sql.getSQLState() : "-";
        return e.getClass().getSimpleName() + "(" + sqlState + ")";
    }

    @Test
    void 잔액_천원에_칠백원_타행_송금과_칠백원_출금을_동시에_보내면_한_건만_성공한다() throws Exception {
        accountNumber = openCommitted();
        deposit(accountService, accountNumber, "1000");
        AtomicInteger success = new AtomicInteger();

        List<Throwable> unexpected = runConcurrently(REQUESTS, Duration.ofSeconds(30), i -> {
            try {
                if (i % 2 == 0) {
                    interbankTransferService.requestInterbankTransfer(
                            newKey(), accountNumber, "088", "100-0000000001", new BigDecimal("700"));
                } else {
                    accountService.withdraw(newKey(), accountNumber, new BigDecimal("700"));
                }
                success.incrementAndGet();
            } catch (BusinessException e) {
                if (e.errorCode() != ErrorCode.INSUFFICIENT_BALANCE) {
                    throw e;
                }
            }
        });

        assertThat(unexpected).isEmpty();
        assertThat(success.get()).isEqualTo(1);
        // 송금이 이겼으면 잔액 1000·보류 700, 출금이 이겼으면 잔액 300·보류 0. 어느 쪽이든 지급 가능 잔액은 300
        assertThat(availableBalance()).isEqualTo("300");
    }

    @Test
    void 같은_타행_송금에_성공과_실패가_동시에_와도_보류는_한_번만_확정되거나_풀린다() throws Exception {
        accountNumber = openCommitted();
        deposit(accountService, accountNumber, "1000");
        UUID transferId = interbankTransferService
                .requestInterbankTransfer(newKey(), accountNumber, "088", "100-0000000001", new BigDecimal("700"))
                .transfer()
                .transactionId();

        List<Throwable> unexpected = runConcurrently(
                REQUESTS,
                Duration.ofSeconds(30),
                i -> interbankTransferService.completeInterbankTransfer(
                        transferId, i % 2 == 0 ? InterbankTransferOutcome.SUCCEEDED : InterbankTransferOutcome.FAILED));

        assertThat(unexpected).isEmpty();
        assertThat(heldAmount()).isEqualTo("0");
        // 성공이 이겼으면 잔액 300·전표 1건, 실패가 이겼으면 잔액 1000·전표 0건
        long entries = entryCount("INTERBANK_TRANSFER");
        assertThat(balance()).isEqualTo(entries == 1 ? "300" : "1000");
        assertThat(entries).isLessThanOrEqualTo(1L);
        assertThat(ledgerReconciliation.findMismatchedAccountIds()).doesNotContain(idOf(jdbcClient, accountNumber));
    }

    private List<Throwable> runConcurrently(Runnable request) throws InterruptedException {
        return runConcurrently(REQUESTS, Duration.ofSeconds(30), i -> request.run());
    }

    // tasks 개 작업을 스레드 REQUESTS 개로 한 번에 출발시키고, 요청 안에서 난 예외를 모아 돌려준다
    private List<Throwable> runConcurrently(int tasks, Duration limit, IntConsumer task) throws InterruptedException {
        ConcurrentLinkedQueue<Throwable> errors = new ConcurrentLinkedQueue<>();
        // 작업이 스레드보다 많으면 먼저 잡힌 스레드 수만큼만 준비를 기다린다(나머지는 줄에서 기다린다)
        CountDownLatch ready = new CountDownLatch(Math.min(tasks, REQUESTS));
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(tasks);
        ExecutorService pool = Executors.newFixedThreadPool(REQUESTS);
        try {
            for (int i = 0; i < tasks; i++) {
                int index = i;
                pool.submit(() -> {
                    ready.countDown();
                    try {
                        start.await();
                        task.accept(index);
                    } catch (Throwable e) {
                        errors.add(e);
                    } finally {
                        done.countDown();
                    }
                });
            }
            ready.await();
            start.countDown();
            assertThat(done.await(limit.toSeconds(), TimeUnit.SECONDS))
                    .as("모든 요청이 끝남")
                    .isTrue();
        } finally {
            // close() 는 작업이 끝날 때까지 기다려, 락 대기에 걸린 요청이 있으면 테스트가 멈춘다
            pool.shutdownNow();
        }
        return List.copyOf(errors);
    }

    private String openCommitted() {
        String number = open(accountService);
        committedAccounts.add(number);
        return number;
    }

    private String balance() {
        return balanceOf(jdbcClient, accountNumber);
    }

    private String heldAmount() {
        return jdbcClient
                .sql("SELECT held_amount::text FROM accounts WHERE account_number = :no")
                .param("no", accountNumber)
                .query(String.class)
                .single();
    }

    private String availableBalance() {
        return jdbcClient
                .sql("SELECT (balance - held_amount)::text FROM accounts WHERE account_number = :no")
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

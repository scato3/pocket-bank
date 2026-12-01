package com.pocketbank.account.domain;

import static com.pocketbank.TestAccounts.balanceOf;
import static com.pocketbank.TestAccounts.ledgerLineCount;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.pocketbank.TestAccounts;
import com.pocketbank.TestcontainersConfiguration;
import com.pocketbank.account.AccountResult;
import com.pocketbank.account.IdempotencyKey;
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

// 요청을 하나씩 보내는 테스트로는 락 버그가 드러나지 않는다. 같은 계좌에 동시에 보내고 불변식(성공 건수·잔액·대사)을 본다
// 테스트 트랜잭션을 끈다. 켜 두면 준비한 계좌·입금이 커밋되지 않아 다른 스레드에서 보이지 않는다. 그래서 만든 데이터는 직접 지운다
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
    LedgerReconciliation ledgerReconciliation;

    @Autowired
    JdbcClient jdbcClient;

    @Autowired
    PlatformTransactionManager transactionManager;

    String accountNumber;
    String otherAccountNumber;

    // 커밋 경로 테스트가 만든 계좌. 테스트가 실패해도 @AfterEach 에서 원장과 함께 지운다(공유 컨테이너 규칙)
    final List<String> committedAccounts = new ArrayList<>();

    // 커밋 경로 테스트가 쓴 멱등키. 앱 계정은 멱등 기록을 지울 수 없어(V13) 소유자 접속으로 지운다
    final List<String> usedIdempotencyKeys = new ArrayList<>();

    @AfterEach
    void 커밋된_계좌_지우기() {
        // 계좌 정리가 실패해도 멱등 기록은 지운다
        try {
            TestAccounts.deleteAll(committedAccounts);
        } finally {
            JdbcClient owner = JdbcClient.create(TestcontainersConfiguration.ownerDataSource());
            usedIdempotencyKeys.forEach(key -> owner.sql("DELETE FROM idempotency_records WHERE idempotency_key = :key")
                    .param("key", key)
                    .update());
        }
    }

    @Test
    void 잔액_만원에_만원_출금을_동시에_보내면_한_건만_성공한다() throws Exception {
        accountNumber = accountService.open("홍길동").accountNumber();
        committedAccounts.add(accountNumber);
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
        committedAccounts.add(accountNumber);

        List<Throwable> unexpected =
                runConcurrently(() -> accountService.deposit(accountNumber, new BigDecimal("1000")));

        assertThat(unexpected).isEmpty();
        assertThat(balance()).isEqualTo(String.valueOf(1000 * REQUESTS));
        assertThat(entryCount("DEPOSIT")).isEqualTo(REQUESTS);
        assertThat(ledgerReconciliation.findAccountsWithBalanceMismatch()).doesNotContain(accountNumber);
    }

    @Test
    void 풀_커넥션에_락_대기_상한이_걸려_있다() {
        assertThat(jdbcClient.sql("SHOW lock_timeout").query(String.class).single())
                .isEqualTo("3s");
    }

    @Test
    void 다른_거래가_계좌를_오래_잠그고_있으면_상한만큼만_기다리고_실패한다() throws Exception {
        accountNumber = accountService.open("홍길동").accountNumber();
        committedAccounts.add(accountNumber);
        accountService.deposit(accountNumber, new BigDecimal("1000"));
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

            assertThatThrownBy(() -> accountService.withdraw(accountNumber, new BigDecimal("100")))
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
        accountNumber = accountService.open("홍길동").accountNumber();
        committedAccounts.add(accountNumber);
        otherAccountNumber = accountService.open("김철수").accountNumber();
        committedAccounts.add(otherAccountNumber);
        accountService.deposit(accountNumber, new BigDecimal("10000"));
        accountService.deposit(otherAccountNumber, new BigDecimal("10000"));
        int transfers = 100; // 스레드 REQUESTS(8)개가 나눠 처리한다

        List<Throwable> errors = runConcurrently(transfers, Duration.ofSeconds(90), i -> {
            // 절반은 A→B, 절반은 B→A
            String from = i % 2 == 0 ? accountNumber : otherAccountNumber;
            String to = i % 2 == 0 ? otherAccountNumber : accountNumber;
            accountService.transfer(from, to, new BigDecimal("100"));
        });

        assertThat(errors).extracting(AccountConcurrencyTest::describe).isEmpty();
        // 양방향 50건씩이라 두 계좌 모두 처음 잔액으로 돌아온다
        assertThat(balance()).isEqualTo("10000");
        assertThat(balanceOf(jdbcClient, otherAccountNumber)).isEqualTo("10000");
        assertThat(entryCount("TRANSFER")).isEqualTo(transfers);
        assertThat(ledgerReconciliation.findAccountsWithBalanceMismatch())
                .doesNotContain(accountNumber, otherAccountNumber);
    }

    @Test
    void 해지와_입금이_동시에_와도_입금이_사라지거나_해지_계좌에_돈이_남지_않는다() throws Exception {
        // 잔액 0 계좌에 해지 1건과 입금 1건을 동시에 보낸다. 끼어드는 순간이 짧아 여러 계좌로 되풀이한다
        for (int round = 0; round < 30; round++) {
            String number = accountService.open("홍길동").accountNumber();
            committedAccounts.add(number);

            List<Throwable> errors = runConcurrently(2, Duration.ofSeconds(30), i -> {
                if (i == 0) {
                    accountService.close(number);
                } else {
                    accountService.deposit(number, new BigDecimal("1000"));
                }
            });

            // 정확히 한쪽만 거부된다: 해지가 먼저면 입금이 ACCOUNT_CLOSED, 입금이 먼저면 해지가 ACCOUNT_BALANCE_REMAINING
            assertThat(errors)
                    .as("%d번째 계좌 오류", round)
                    .singleElement()
                    .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.errorCode())
                            .isIn(ErrorCode.ACCOUNT_CLOSED, ErrorCode.ACCOUNT_BALANCE_REMAINING));
            // 입금이 반영됐으면 잔액·원장 줄이 있고 계좌는 열려 있다. 해지됐으면 둘 다 없다. 잔액만 0 이면 입금이 사라진 것이다
            long lines = ledgerLineCount(jdbcClient, number);
            assertThat(balanceOf(jdbcClient, number))
                    .as("%d번째 계좌 잔액(원장 줄 %d개)", round, lines)
                    .isEqualTo(lines == 0 ? "0" : "1000");
            assertThat(statusOf(number)).as("%d번째 계좌 상태", round).isEqualTo(lines == 0 ? "CLOSED" : "ACTIVE");
            assertThat(ledgerReconciliation.findAccountsWithBalanceMismatch()).doesNotContain(number);
        }
    }

    @Test
    void 동시에_이체해도_하루_한도를_넘지_않는다() throws Exception {
        // 100만 원 이체 8건을 동시에 보낸다. 한도 500만 원이라 정확히 5건만 성공해야 한다
        accountNumber = accountService.open("홍길동").accountNumber();
        committedAccounts.add(accountNumber);
        otherAccountNumber = accountService.open("김철수").accountNumber();
        committedAccounts.add(otherAccountNumber);
        accountService.deposit(accountNumber, new BigDecimal("10000000"));

        List<Throwable> errors = runConcurrently(
                () -> accountService.transfer(accountNumber, otherAccountNumber, new BigDecimal("1000000")));

        assertThat(errors).hasSize(REQUESTS - 5).allSatisfy(e -> assertThat(e)
                .isInstanceOfSatisfying(BusinessException.class, b -> assertThat(b.errorCode())
                        .isEqualTo(ErrorCode.DAILY_TRANSFER_LIMIT_EXCEEDED)));
        assertThat(balance()).isEqualTo("5000000");
        assertThat(balanceOf(jdbcClient, otherAccountNumber)).isEqualTo("5000000");
    }

    @Test
    void 같은_키로_출금을_동시에_보내도_한_번만_출금되고_모두_같은_결과를_받는다() throws Exception {
        // 레슨 9 통과 기준. 뒤 요청들은 멱등 기록 선점에서 앞 트랜잭션을 기다렸다가 커밋된 결과를 받는다
        accountNumber = accountService.open("홍길동").accountNumber();
        committedAccounts.add(accountNumber);
        accountService.deposit(accountNumber, new BigDecimal("10000"));
        IdempotencyKey key = newIdempotencyKey();
        ConcurrentLinkedQueue<AccountResult> results = new ConcurrentLinkedQueue<>();

        List<Throwable> errors =
                runConcurrently(() -> results.add(accountService.withdraw(key, accountNumber, new BigDecimal("3000"))));

        assertThat(errors).isEmpty();
        assertThat(results).hasSize(REQUESTS).allSatisfy(result -> assertThat(result.balance())
                .isEqualByComparingTo("7000"));
        assertThat(balance()).isEqualTo("7000");
        assertThat(entryCount("WITHDRAWAL")).isEqualTo(1L);
    }

    @Test
    void 업무_오류로_끝난_요청은_같은_키로_다시_보내면_새로_처리된다() {
        // 사용자 결정: 실패는 기록하지 않는다. 잔액 부족으로 거부된 뒤 입금이 들어오면 같은 키의 재시도가 성공한다
        accountNumber = accountService.open("홍길동").accountNumber();
        committedAccounts.add(accountNumber);
        IdempotencyKey key = newIdempotencyKey();

        assertThatThrownBy(() -> accountService.withdraw(key, accountNumber, new BigDecimal("3000")))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.errorCode())
                        .isEqualTo(ErrorCode.INSUFFICIENT_BALANCE));
        accountService.deposit(accountNumber, new BigDecimal("10000"));

        assertThat(accountService
                        .withdraw(key, accountNumber, new BigDecimal("3000"))
                        .balance())
                .isEqualByComparingTo("7000");
        assertThat(balance()).isEqualTo("7000");
    }

    @Test
    void 같은_거래를_동시에_여러_번_취소해도_한_번만_취소된다() throws Exception {
        // 원전표를 잠가 줄을 세운다. 뒤 요청은 커밋된 REVERSED 를 읽고 TRANSACTION_ALREADY_CANCELED 가 된다
        // 잠그지 않으면 뒤 요청이 옛 POSTED 를 읽고 진행해, 이미 0 이 된 잔액에서 INSUFFICIENT_BALANCE 로 끝난다
        accountNumber = accountService.open("홍길동").accountNumber();
        committedAccounts.add(accountNumber);
        accountService.deposit(accountNumber, new BigDecimal("10000"));
        UUID depositId = lastTransactionOf(accountNumber);
        AtomicInteger success = new AtomicInteger();

        List<Throwable> errors = runConcurrently(() -> {
            accountService.cancel(accountNumber, depositId);
            success.incrementAndGet();
        });

        assertThat(errors).as("거절 사유").hasSize(REQUESTS - 1).allSatisfy(e -> assertThat(e)
                .as(describe(e))
                .isInstanceOfSatisfying(BusinessException.class, b -> assertThat(b.errorCode())
                        .isEqualTo(ErrorCode.TRANSACTION_ALREADY_CANCELED)));
        assertThat(success.get()).isEqualTo(1);
        assertThat(balance()).isEqualTo("0");
        assertThat(entryCount("REVERSAL")).isEqualTo(1L);
        assertThat(ledgerReconciliation.findAccountsWithBalanceMismatch()).doesNotContain(accountNumber);
    }

    @Test
    void 출금을_동시에_여러_번_취소해도_한_번만_돌려받는다() throws Exception {
        // 돈이 들어오는 취소라 잔액 검사가 막아 주지 않는다. 원전표 잠금이 1차, reversal_of UNIQUE(V10)가 2차 방어선이다
        accountNumber = accountService.open("홍길동").accountNumber();
        committedAccounts.add(accountNumber);
        accountService.deposit(accountNumber, new BigDecimal("10000"));
        accountService.withdraw(accountNumber, new BigDecimal("3000"));
        UUID withdrawalId = lastTransactionOf(accountNumber);

        List<Throwable> errors = runConcurrently(() -> accountService.cancel(accountNumber, withdrawalId));

        assertThat(errors).as("거절 사유").hasSize(REQUESTS - 1).allSatisfy(e -> assertThat(e)
                .as(describe(e))
                .isInstanceOfSatisfying(BusinessException.class, b -> assertThat(b.errorCode())
                        .isEqualTo(ErrorCode.TRANSACTION_ALREADY_CANCELED)));
        assertThat(balance()).isEqualTo("10000");
        assertThat(entryCount("REVERSAL")).isEqualTo(1L);
    }

    @Test
    void 이체_취소와_받은_계좌_입금이_동시에_와도_입금이_사라지지_않는다() throws Exception {
        // 취소는 원장 줄의 계좌 id 로 잠글 순서(계좌번호)를 정한다. 이때 계좌 엔티티를 락 없이 읽으면, 잠근 뒤에도 그 오래된
        // 엔티티(입금 전 잔액)로 계산해 덮어써 입금이 사라진다(lock-first-query). 끼어드는 순간이 짧아 여러 쌍으로 되풀이한다
        for (int round = 0; round < 20; round++) {
            String sender = accountService.open("홍길동").accountNumber();
            committedAccounts.add(sender);
            String receiver = accountService.open("김철수").accountNumber();
            committedAccounts.add(receiver);
            accountService.deposit(sender, new BigDecimal("1000"));
            accountService.transfer(sender, receiver, new BigDecimal("200"));
            UUID transferId = lastTransactionOf(sender);

            List<Throwable> errors = runConcurrently(2, Duration.ofSeconds(30), i -> {
                if (i == 0) {
                    accountService.cancel(sender, transferId);
                } else {
                    accountService.deposit(receiver, new BigDecimal("1000"));
                }
            });

            assertThat(errors).as("%d번째 오류", round).isEmpty();
            assertThat(balanceOf(jdbcClient, sender)).as("%d번째 보낸 계좌", round).isEqualTo("1000");
            assertThat(balanceOf(jdbcClient, receiver)).as("%d번째 받은 계좌", round).isEqualTo("1000");
            assertThat(ledgerReconciliation.findAccountsWithBalanceMismatch()).doesNotContain(sender, receiver);
        }
    }

    // 데드락(40P01)과 락 대기 초과(55P03)가 같은 예외 클래스라 SQLState 를 함께 보여 준다
    private static String describe(Throwable e) {
        String sqlState =
                NestedExceptionUtils.getMostSpecificCause(e) instanceof SQLException sql ? sql.getSQLState() : "-";
        return e.getClass().getSimpleName() + "(" + sqlState + ")";
    }

    private List<Throwable> runConcurrently(Runnable request) throws InterruptedException {
        return runConcurrently(REQUESTS, Duration.ofSeconds(30), i -> request.run());
    }

    // 작업 tasks 개를 스레드 REQUESTS 개로 돌린다. 스레드마다 첫 작업을 준비시킨 뒤 한 번에 출발시킨다
    // 요청 안에서 난 예외를 모아 돌려준다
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

    private IdempotencyKey newIdempotencyKey() {
        String key = UUID.randomUUID().toString();
        usedIdempotencyKeys.add(key);
        return new IdempotencyKey(key);
    }

    // 계좌의 가장 최근 거래번호(밖에 내보내는 public_id)
    private UUID lastTransactionOf(String number) {
        return jdbcClient
                .sql("SELECT public_id FROM journal_entries WHERE id = (SELECT MAX(journal_entry_id) FROM journal_lines"
                        + " WHERE account_id = (SELECT id FROM accounts WHERE account_number = :no))")
                .param("no", number)
                .query(UUID.class)
                .single();
    }

    private String statusOf(String number) {
        return jdbcClient
                .sql("SELECT status FROM accounts WHERE account_number = :no")
                .param("no", number)
                .query(String.class)
                .single();
    }

    private String balance() {
        return balanceOf(jdbcClient, accountNumber);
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

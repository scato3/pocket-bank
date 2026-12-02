package com.pocketbank.account.domain;

import static com.pocketbank.TestAccounts.balanceOf;
import static com.pocketbank.TestAccounts.ledgerLineCount;
import static com.pocketbank.TestIdempotencyKeys.newKey;
import static com.pocketbank.shared.BusinessErrorAssertions.assertRejected;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;

import com.pocketbank.TestAccounts;
import com.pocketbank.TestcontainersConfiguration;
import com.pocketbank.account.AccountResult;
import com.pocketbank.account.AccountStatus;
import com.pocketbank.account.TransactionResult;
import com.pocketbank.shared.ErrorCode;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@DataJpaTest
// @DataJpaTest 는 @Service 와 운영 ClockConfig 를 스캔하지 않아 직접 넣는다. Clock 빈은 StepClockConfig 의 StepClock 하나다
@Import({
    TestcontainersConfiguration.class,
    AccountService.class,
    DailyTransferLimit.class,
    IdempotencyStore.class,
    LedgerReconciliation.class,
    AccountServiceTest.StepClockConfig.class
})
class AccountServiceTest {

    static final Instant FIXED_NOW = Instant.parse("2026-11-17T09:00:00Z");

    @TestConfiguration
    static class StepClockConfig {
        @Bean
        StepClock clock() {
            return new StepClock(FIXED_NOW);
        }
    }

    // 컨텍스트를 같이 쓰는 테스트끼리 시계 상태가 새지 않게 되돌린다
    @AfterEach
    void 시계_되돌리기() {
        clock.reset(FIXED_NOW);
    }

    @Autowired
    StepClock clock;

    @Autowired
    AccountService accountService;

    @Autowired
    AccountRepository accountRepository;

    @Autowired
    EntityManager entityManager;

    // 기본은 실제 save 를 그대로 부른다. 원장 저장 실패를 만들 때만 doThrow 로 바꾼다(테스트마다 초기화된다)
    @MockitoSpyBean
    JournalEntryRepository journalEntryRepository;

    @Autowired
    JdbcClient jdbcClient;

    @Autowired
    LedgerReconciliation ledgerReconciliation;

    @Autowired
    PlatformTransactionManager transactionManager;

    // 커밋 경로 테스트가 만든 계좌. 테스트가 실패해도 @AfterEach 에서 원장과 함께 지운다(공유 컨테이너 규칙)
    final List<String> committedAccounts = new ArrayList<>();

    @AfterEach
    void 커밋된_계좌_지우기() {
        TestAccounts.deleteAll(committedAccounts);
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void 트랜잭션_밖에서_개설하면_DB에_커밋되어_다른_조회에서도_보인다() {
        // 다른 테스트는 @DataJpaTest 트랜잭션 안이라 서비스가 readOnly 여도 통과한다. 이 테스트만 실패한다
        //   (확인: readOnly = true 로 바꾸면 "cannot execute nextval() in a read-only transaction")
        // 한계: @Transactional 을 지워도 통과한다(확인함). save() 가 자기 트랜잭션으로 커밋해서다
        //   입금 + 원장 단계의 "중간 실패 시 전부 롤백" 테스트로 따로 잡는다
        String accountNumber = accountService.open("박영희").accountNumber();
        committedAccounts.add(accountNumber);
        assertThat(accountRepository.findByAccountNumber(accountNumber)).isPresent();
    }

    @Test
    void 계좌를_개설하면_발급한_계좌번호로_저장된다() {
        AccountResult opened = accountService.open(" 홍길동 ");

        entityManager.flush();
        entityManager.clear();

        assertThat(opened.accountNumber()).matches("100-\\d{10}");
        // toResult 에서 필드를 잘못 옮기면 여기서 실패
        assertThat(opened.ownerName()).isEqualTo("홍길동");
        assertThat(opened.balance()).isEqualByComparingTo("0");
        assertThat(opened.status()).isEqualTo(AccountStatus.ACTIVE);
        AccountEntity found =
                accountRepository.findByAccountNumber(opened.accountNumber()).orElseThrow();
        assertThat(found.getOwnerName()).isEqualTo("홍길동");
        assertThat(found.getBalance()).isEqualByComparingTo("0");
    }

    @Test
    void 개설_시각은_주입받은_Clock의_시각이다() {
        AccountResult opened = accountService.open("홍길동");

        // 서비스가 Instant.now() 를 직접 부르면 실패한다
        assertThat(opened.openedAt()).isEqualTo(FIXED_NOW);
    }

    @Test
    void 두_번_개설하면_서로_다른_계좌번호가_발급된다() {
        String first = accountService.open("김철수").accountNumber();
        String second = accountService.open("김철수").accountNumber();

        assertThat(first).isNotEqualTo(second);
    }

    @Test
    void 예금주_이름이_비어_있으면_개설되지_않는다() {
        assertRejected(() -> accountService.open("  "), ErrorCode.INVALID_OWNER_NAME);
    }

    @Test
    void 입금하면_잔액이_늘고_차변_현금_대변_고객예금_전표가_남는다() {
        String accountNumber = accountService.open("홍길동").accountNumber();

        TransactionResult result = accountService.deposit(newKey(), accountNumber, new BigDecimal("1000"));
        entityManager.flush();
        entityManager.clear();

        assertThat(result.account().balance()).isEqualByComparingTo("1000");
        // 이번 거래(방금 남긴 전표)를 거래번호로 알려 준다. 내역을 다시 조회하지 않아도 취소할 수 있다
        assertThat(result.transactionId()).isEqualTo(latestTransactionId());
        assertThat(result.originalTransactionId()).isNull();
        assertThat(result.postedAt()).isNotNull();
        assertThat(balanceOf(jdbcClient, accountNumber)).isEqualTo("1000");
        assertThat(journalLinesOf(accountNumber)).containsExactly("CASH:DEBIT:1000", "CUSTOMER_DEPOSIT:CREDIT:1000");
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void 트랜잭션_밖에서_입금하면_잔액과_원장이_함께_커밋된다() {
        // 테스트 트랜잭션 안에서는 서비스에 @Transactional 이 없어도 통과한다. 운영처럼 서비스가 트랜잭션을 열어야 하는지 본다
        String accountNumber = accountService.open("박영희").accountNumber();
        committedAccounts.add(accountNumber);
        accountService.deposit(newKey(), accountNumber, new BigDecimal("1000"));

        assertThat(balanceOf(jdbcClient, accountNumber)).isEqualTo("1000");
        assertThat(ledgerLineCount(jdbcClient, accountNumber)).isEqualTo(1L);
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void 원장_저장이_실패하면_잔액도_그대로다() {
        // 한계: 이 테스트 혼자서는 @Transactional 을 지워도 통과한다(확인함). 트랜잭션이 없으면 잔액이 애초에 저장되지
        //   않아서다. 바로 위 커밋 테스트가 그 경우를 잡으므로 둘이 짝이다
        String accountNumber = accountService.open("박영희").accountNumber();
        committedAccounts.add(accountNumber);
        doThrow(new IllegalStateException("원장 저장 실패"))
                .when(journalEntryRepository)
                .save(any());
        assertThatThrownBy(() -> accountService.deposit(newKey(), accountNumber, new BigDecimal("1000")))
                .isInstanceOf(IllegalStateException.class);

        assertThat(balanceOf(jdbcClient, accountNumber)).isEqualTo("0");
        assertThat(ledgerLineCount(jdbcClient, accountNumber)).isZero();
    }

    @Test
    void 원장에는_정수로_맞춘_금액을_적는다() {
        String accountNumber = accountService.open("홍길동").accountNumber();

        accountService.deposit(newKey(), accountNumber, new BigDecimal("1E+3"));

        // DB 는 1E+3 도 1000 으로 저장해 DB 값으로는 구분이 안 된다. 원장 엔티티에 넘긴 값을 직접 본다
        verify(journalEntryRepository).save(argThat(entry -> entry.getLines().stream()
                .allMatch(line -> line.getAmount().scale() == 0
                        && line.getAmount().toPlainString().equals("1000"))));
    }

    @Test
    void 거부된_금액이면_원장을_쓰지_않는다() {
        String accountNumber = accountService.open("홍길동").accountNumber();

        assertRejected(
                () -> accountService.deposit(newKey(), accountNumber, new BigDecimal("100.5")),
                ErrorCode.INVALID_AMOUNT);

        assertThat(ledgerLinesOf(accountNumber)).isZero();
    }

    @Test
    void 잔액_한도를_넘는_입금이면_원장을_쓰지_않는다() {
        String accountNumber = accountService.open("홍길동").accountNumber();
        accountService.deposit(newKey(), accountNumber, new BigDecimal("9999999999999999999"));

        assertRejected(
                () -> accountService.deposit(newKey(), accountNumber, BigDecimal.ONE),
                ErrorCode.BALANCE_LIMIT_EXCEEDED);

        assertThat(ledgerLinesOf(accountNumber)).isEqualTo(1L); // 첫 입금분만
    }

    @Test
    void 없는_계좌에는_입금할_수_없다() {
        long linesBefore = allLedgerLines();
        assertRejected(
                () -> accountService.deposit(newKey(), "100-9999999999", new BigDecimal("1000")),
                ErrorCode.ACCOUNT_NOT_FOUND);

        assertThat(allLedgerLines()).isEqualTo(linesBefore);
    }

    @Test
    void 출금하면_잔액이_줄고_차변_고객예금_대변_현금_전표가_남는다() {
        String accountNumber = accountService.open("홍길동").accountNumber();
        accountService.deposit(newKey(), accountNumber, new BigDecimal("1000"));

        TransactionResult result = accountService.withdraw(newKey(), accountNumber, new BigDecimal("300"));
        entityManager.flush();
        entityManager.clear();

        assertThat(result.account().balance()).isEqualByComparingTo("700");
        assertThat(result.transactionId()).isEqualTo(latestTransactionId());
        assertThat(balanceOf(jdbcClient, accountNumber)).isEqualTo("700");
        assertThat(journalLinesOf(accountNumber))
                .containsExactly(
                        "CASH:DEBIT:1000",
                        "CUSTOMER_DEPOSIT:CREDIT:1000",
                        "CUSTOMER_DEPOSIT:DEBIT:300",
                        "CASH:CREDIT:300");
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void 트랜잭션_밖에서_출금하면_잔액과_원장이_함께_커밋되고_대사가_맞는다() {
        // 커밋해야 V4 차대 트리거가 돈다. 대사는 원장으로 계산한 잔액(대변 1000 − 차변 300)과 계좌 잔액을 비교한다
        String accountNumber = accountService.open("박영희").accountNumber();
        committedAccounts.add(accountNumber);
        accountService.deposit(newKey(), accountNumber, new BigDecimal("1000"));
        accountService.withdraw(newKey(), accountNumber, new BigDecimal("300"));

        assertThat(balanceOf(jdbcClient, accountNumber)).isEqualTo("700");
        assertThat(ledgerLineCount(jdbcClient, accountNumber)).isEqualTo(2L);
        assertThat(ledgerReconciliation.findAccountsWithBalanceMismatch()).doesNotContain(accountNumber);
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void 출금_원장_저장이_실패하면_잔액도_그대로다() {
        String accountNumber = accountService.open("박영희").accountNumber();
        committedAccounts.add(accountNumber);
        accountService.deposit(newKey(), accountNumber, new BigDecimal("1000"));
        doThrow(new IllegalStateException("원장 저장 실패"))
                .when(journalEntryRepository)
                .save(any());

        assertThatThrownBy(() -> accountService.withdraw(newKey(), accountNumber, new BigDecimal("300")))
                .isInstanceOf(IllegalStateException.class);

        assertThat(balanceOf(jdbcClient, accountNumber)).isEqualTo("1000");
        assertThat(ledgerLineCount(jdbcClient, accountNumber)).isEqualTo(1L); // 입금분만
    }

    @Test
    void 잔액보다_큰_출금은_INSUFFICIENT_BALANCE이고_원장을_쓰지_않는다() {
        String accountNumber = accountService.open("홍길동").accountNumber();
        accountService.deposit(newKey(), accountNumber, new BigDecimal("1000"));

        assertRejected(
                () -> accountService.withdraw(newKey(), accountNumber, new BigDecimal("1001")),
                ErrorCode.INSUFFICIENT_BALANCE);

        assertThat(ledgerLinesOf(accountNumber)).isEqualTo(1L); // 입금분만
    }

    @Test
    void 없는_계좌에서는_출금할_수_없다() {
        long linesBefore = allLedgerLines();
        assertRejected(
                () -> accountService.withdraw(newKey(), "100-9999999999", new BigDecimal("1000")),
                ErrorCode.ACCOUNT_NOT_FOUND);

        assertThat(allLedgerLines()).isEqualTo(linesBefore);
    }

    @Test
    void 이체하면_보내는_계좌는_줄고_받는_계좌는_늘고_전표가_하나_남는다() {
        String from = accountService.open("홍길동").accountNumber();
        String to = accountService.open("김철수").accountNumber();
        accountService.deposit(newKey(), from, new BigDecimal("1000"));

        TransactionResult result = accountService.transfer(newKey(), from, to, new BigDecimal("300"));
        entityManager.flush();
        entityManager.clear();

        assertThat(result.account().accountNumber()).isEqualTo(from); // 보내는 계좌의 결과를 돌려준다
        assertThat(result.transactionId()).isEqualTo(latestTransactionId());
        assertThat(result.account().balance()).isEqualByComparingTo("700");
        assertThat(balanceOf(jdbcClient, from)).isEqualTo("700");
        assertThat(balanceOf(jdbcClient, to)).isEqualTo("300");
        assertThat(journalLinesOf(to)).containsExactly("CUSTOMER_DEPOSIT:DEBIT:300", "CUSTOMER_DEPOSIT:CREDIT:300");
    }

    @Test
    void 같은_계좌로는_이체할_수_없다() {
        String account = accountService.open("홍길동").accountNumber();
        accountService.deposit(newKey(), account, new BigDecimal("1000"));

        assertRejected(
                () -> accountService.transfer(newKey(), account, account, new BigDecimal("300")),
                ErrorCode.SAME_ACCOUNT_TRANSFER);

        assertThat(ledgerLinesOf(account)).isEqualTo(1L); // 입금분만
    }

    @Test
    void 잔액보다_큰_이체는_INSUFFICIENT_BALANCE이고_두_계좌_모두_그대로다() {
        String from = accountService.open("홍길동").accountNumber();
        String to = accountService.open("김철수").accountNumber();
        accountService.deposit(newKey(), from, new BigDecimal("1000"));

        assertRejected(
                () -> accountService.transfer(newKey(), from, to, new BigDecimal("1001")),
                ErrorCode.INSUFFICIENT_BALANCE);

        assertThat(ledgerLinesOf(from)).isEqualTo(1L); // 입금분만
        assertThat(ledgerLinesOf(to)).isZero();
        assertThat(balanceOf(jdbcClient, from)).isEqualTo("1000");
        assertThat(balanceOf(jdbcClient, to)).isEqualTo("0");
    }

    @Test
    void 없는_계좌와는_이체할_수_없다() {
        String account = accountService.open("홍길동").accountNumber();
        accountService.deposit(newKey(), account, new BigDecimal("1000"));

        // 100-0000000000 은 발급되지 않는 번호(시퀀스는 1부터)라 먼저 잠그는 쪽이 없는 경우도 탄다
        for (String[] pair : new String[][] {{account, "100-9999999999"}, {"100-0000000000", account}}) {
            assertRejected(
                    () -> accountService.transfer(newKey(), pair[0], pair[1], new BigDecimal("300")),
                    ErrorCode.ACCOUNT_NOT_FOUND);
        }
        assertThat(ledgerLinesOf(account)).isEqualTo(1L); // 입금분만
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void 받는_계좌가_한도를_넘으면_이미_줄인_보내는_계좌도_롤백된다() {
        // 보내는 쪽 withdraw 가 끝난 뒤 받는 쪽 deposit 에서 실패하는 유일한 경로. 커밋 경로라야 롤백을 확인할 수 있다
        String from = accountService.open("홍길동").accountNumber();
        committedAccounts.add(from);
        String to = accountService.open("김철수").accountNumber();
        committedAccounts.add(to);
        accountService.deposit(newKey(), from, new BigDecimal("1000"));
        accountService.deposit(newKey(), to, new BigDecimal("9999999999999999999"));

        assertRejected(
                () -> accountService.transfer(newKey(), from, to, BigDecimal.ONE), ErrorCode.BALANCE_LIMIT_EXCEEDED);

        assertThat(balanceOf(jdbcClient, from)).isEqualTo("1000");
        assertThat(balanceOf(jdbcClient, to)).isEqualTo("9999999999999999999");
        assertThat(ledgerLineCount(jdbcClient, from)).isEqualTo(1L); // 입금분만
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void 이체_원장_저장이_실패하면_두_계좌_모두_그대로다() {
        String from = accountService.open("홍길동").accountNumber();
        committedAccounts.add(from);
        String to = accountService.open("김철수").accountNumber();
        committedAccounts.add(to);
        accountService.deposit(newKey(), from, new BigDecimal("1000"));
        doThrow(new IllegalStateException("원장 저장 실패"))
                .when(journalEntryRepository)
                .save(any());

        assertThatThrownBy(() -> accountService.transfer(newKey(), from, to, new BigDecimal("300")))
                .isInstanceOf(IllegalStateException.class);

        assertThat(balanceOf(jdbcClient, from)).isEqualTo("1000");
        assertThat(balanceOf(jdbcClient, to)).isEqualTo("0");
        assertThat(ledgerLineCount(jdbcClient, to)).isZero();
    }

    @Test
    void 정지_계좌에서_출금하면_ACCOUNT_SUSPENDED이고_원장을_쓰지_않는다() {
        String account = accountService.open("홍길동").accountNumber();
        accountService.deposit(newKey(), account, new BigDecimal("1000"));
        changeStatus(account, AccountStatus.SUSPENDED);

        assertRejected(
                () -> accountService.withdraw(newKey(), account, new BigDecimal("300")), ErrorCode.ACCOUNT_SUSPENDED);

        assertThat(ledgerLinesOf(account)).isEqualTo(1L); // 입금분만
        assertThat(balanceOf(jdbcClient, account)).isEqualTo("1000");
    }

    @Test
    void 정지_계좌로_입금과_이체_받기는_된다() {
        String suspended = accountService.open("홍길동").accountNumber();
        String sender = accountService.open("김철수").accountNumber();
        accountService.deposit(newKey(), sender, new BigDecimal("1000"));
        changeStatus(suspended, AccountStatus.SUSPENDED);

        accountService.deposit(newKey(), suspended, new BigDecimal("100"));
        accountService.transfer(newKey(), sender, suspended, new BigDecimal("300"));
        entityManager.flush();

        assertThat(balanceOf(jdbcClient, suspended)).isEqualTo("400");
        assertThat(balanceOf(jdbcClient, sender)).isEqualTo("700");
    }

    @Test
    void 정지_계좌에서_이체를_보내면_ACCOUNT_SUSPENDED이고_두_계좌_모두_그대로다() {
        String from = accountService.open("홍길동").accountNumber();
        String to = accountService.open("김철수").accountNumber();
        accountService.deposit(newKey(), from, new BigDecimal("1000"));
        changeStatus(from, AccountStatus.SUSPENDED);

        assertRejected(
                () -> accountService.transfer(newKey(), from, to, new BigDecimal("300")), ErrorCode.ACCOUNT_SUSPENDED);

        assertThat(ledgerLinesOf(from)).isEqualTo(1L); // 입금분만
        assertThat(ledgerLinesOf(to)).isZero();
        assertThat(balanceOf(jdbcClient, from)).isEqualTo("1000");
        assertThat(balanceOf(jdbcClient, to)).isEqualTo("0");
    }

    @Test
    void 해지_계좌로_입금하면_ACCOUNT_CLOSED이고_원장을_쓰지_않는다() {
        String account = accountService.open("홍길동").accountNumber();
        changeStatus(account, AccountStatus.CLOSED);

        // flush 까지 해야 DB 제약(해지 계좌 잔액 0원) 위반도 여기서 드러난다
        assertRejected(
                () -> {
                    accountService.deposit(newKey(), account, new BigDecimal("1000"));
                    entityManager.flush();
                },
                ErrorCode.ACCOUNT_CLOSED);

        assertThat(ledgerLinesOf(account)).isZero();
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED) // 커밋 경로라야 보내는 계좌 차감이 롤백됐는지 확인할 수 있다
    void 해지_계좌로_이체하면_TRANSFER_RECEIVER_CLOSED이고_보내는_계좌도_롤백된다() {
        String from = accountService.open("홍길동").accountNumber();
        committedAccounts.add(from);
        String closed = accountService.open("김철수").accountNumber();
        committedAccounts.add(closed);
        accountService.deposit(newKey(), from, new BigDecimal("1000"));
        changeStatusCommitted(closed, AccountStatus.CLOSED);

        assertRejected(
                () -> accountService.transfer(newKey(), from, closed, new BigDecimal("300")),
                ErrorCode.TRANSFER_RECEIVER_CLOSED);

        assertThat(balanceOf(jdbcClient, from)).isEqualTo("1000");
        assertThat(ledgerLineCount(jdbcClient, from)).isEqualTo(1L); // 입금분만
    }

    @Test
    void 받는_계좌가_해지됐으면_보내는_계좌_잔액보다_먼저_알린다() {
        // 잔액 부족을 먼저 알리면 고객이 금액을 고쳐 다시 보낸 뒤에야 받는 계좌가 해지된 걸 안다
        String from = accountService.open("홍길동").accountNumber();
        String closed = accountService.open("김철수").accountNumber();
        changeStatus(closed, AccountStatus.CLOSED);

        assertRejected(
                () -> accountService.transfer(newKey(), from, closed, new BigDecimal("300")),
                ErrorCode.TRANSFER_RECEIVER_CLOSED);
    }

    @Test
    void 보내는_계좌가_정지되고_받는_계좌가_해지됐으면_보내는_계좌_상태를_먼저_알린다() {
        String from = accountService.open("홍길동").accountNumber();
        String closed = accountService.open("김철수").accountNumber();
        accountService.deposit(newKey(), from, new BigDecimal("1000"));
        changeStatus(from, AccountStatus.SUSPENDED);
        changeStatus(closed, AccountStatus.CLOSED);

        assertRejected(
                () -> accountService.transfer(newKey(), from, closed, new BigDecimal("300")),
                ErrorCode.ACCOUNT_SUSPENDED);
    }

    @Test
    void 정지하고_풀고_해지하면_결과와_DB의_상태가_바뀐다() {
        String account = accountService.open("홍길동").accountNumber();

        assertThat(accountService.suspend(account).status()).isEqualTo(AccountStatus.SUSPENDED);
        assertThat(statusOf(account)).isEqualTo("SUSPENDED");
        assertThat(accountService.reactivate(account).status()).isEqualTo(AccountStatus.ACTIVE);
        assertThat(statusOf(account)).isEqualTo("ACTIVE");
        assertThat(accountService.close(account).status()).isEqualTo(AccountStatus.CLOSED);
        assertThat(statusOf(account)).isEqualTo("CLOSED");
    }

    @Test
    void 해지해도_계좌와_원장은_남는다() {
        String account = accountService.open("홍길동").accountNumber();
        accountService.deposit(newKey(), account, new BigDecimal("1000"));
        accountService.withdraw(newKey(), account, new BigDecimal("1000"));

        accountService.close(account);

        assertThat(statusOf(account)).isEqualTo("CLOSED");
        assertThat(ledgerLinesOf(account)).isEqualTo(2L); // 입금·출금 줄이 그대로
    }

    @Test
    void 잔액이_남은_계좌는_해지되지_않는다() {
        String account = accountService.open("홍길동").accountNumber();
        accountService.deposit(newKey(), account, new BigDecimal("1"));

        assertRejected(() -> accountService.close(account), ErrorCode.ACCOUNT_BALANCE_REMAINING);
        assertThat(statusOf(account)).isEqualTo("ACTIVE");
    }

    @Test
    void 없는_계좌의_상태는_바꿀_수_없다() {
        assertRejected(() -> accountService.suspend("100-9999999999"), ErrorCode.ACCOUNT_NOT_FOUND);
        assertRejected(() -> accountService.reactivate("100-9999999999"), ErrorCode.ACCOUNT_NOT_FOUND);
        assertRejected(() -> accountService.close("100-9999999999"), ErrorCode.ACCOUNT_NOT_FOUND);
    }

    private String statusOf(String accountNumber) {
        entityManager.flush();
        return jdbcClient
                .sql("SELECT status FROM accounts WHERE account_number = :no")
                .param("no", accountNumber)
                .query(String.class)
                .single();
    }

    @Test
    void 오늘_보낸_합계가_하루_한도와_같아질_때까지는_이체되고_넘으면_거부된다() {
        // 한도 500만 원(application.yml). 같아지는 것까지는 된다
        String from = accountService.open("홍길동").accountNumber();
        String to = accountService.open("김철수").accountNumber();
        accountService.deposit(newKey(), from, new BigDecimal("6000000"));
        accountService.transfer(newKey(), from, to, new BigDecimal("3000000"));
        accountService.transfer(newKey(), from, to, new BigDecimal("2000000"));

        assertRejected(
                () -> accountService.transfer(newKey(), from, to, BigDecimal.ONE),
                ErrorCode.DAILY_TRANSFER_LIMIT_EXCEEDED);

        assertThat(balanceOf(jdbcClient, from)).isEqualTo("1000000");
        assertThat(ledgerLinesOf(to)).isEqualTo(2L); // 성공한 이체 2건만
    }

    @Test
    void 출금은_이체_한도에_넣지_않는다() {
        String from = accountService.open("홍길동").accountNumber();
        String to = accountService.open("김철수").accountNumber();
        accountService.deposit(newKey(), from, new BigDecimal("10000000"));
        accountService.withdraw(newKey(), from, new BigDecimal("6000000"));

        accountService.transfer(newKey(), from, to, new BigDecimal("4000000"));
        entityManager.flush();

        assertThat(balanceOf(jdbcClient, to)).isEqualTo("4000000");
    }

    @Test
    void 한국_자정에_한_이체는_UTC로는_어제여도_오늘_한도에_들어간다() {
        // 지금(FIXED_NOW)은 2026-11-17 09:00 UTC = 한국 11-17 18:00. 한국 오늘은 11-16 15:00 UTC(한국 자정) 부터다
        // 정확히 그 순간의 이체를 넣는다. UTC 날짜(11-16)로 세거나 자정을 포함하지 않으면(> 대신 >=) 빠져 한도를 넘는다
        String from = accountService.open("홍길동").accountNumber();
        String to = accountService.open("김철수").accountNumber();
        accountService.deposit(newKey(), from, new BigDecimal("10000000"));
        insertTransfer(from, to, "4000000", "2026-11-16T15:00:00Z");

        assertRejected(
                () -> accountService.transfer(newKey(), from, to, new BigDecimal("2000000")),
                ErrorCode.DAILY_TRANSFER_LIMIT_EXCEEDED);
    }

    @Test
    void 한국_날짜로_어제인_이체는_24시간_안이어도_한도에_넣지_않는다() {
        // 11-16 14:59:59 UTC 는 한국 11-16 23:59:59(어제)다. 최근 24시간으로 세면 들어가 한도에 걸린다
        String from = accountService.open("홍길동").accountNumber();
        String to = accountService.open("김철수").accountNumber();
        accountService.deposit(newKey(), from, new BigDecimal("10000000"));
        insertTransfer(from, to, "4000000", "2026-11-16T14:59:59Z");

        accountService.transfer(newKey(), from, to, new BigDecimal("5000000"));
        entityManager.flush();

        assertThat(balanceOf(jdbcClient, to)).isEqualTo("5000000");
    }

    @Test
    void 오늘_받은_이체는_보낸_합계에_넣지_않는다() {
        // 보내는 계좌가 받은 이체는 같은 전표의 대변 줄이다. 차변만 세야 한다
        String account = accountService.open("홍길동").accountNumber();
        String other = accountService.open("김철수").accountNumber();
        accountService.deposit(newKey(), other, new BigDecimal("4000000"));
        accountService.transfer(newKey(), other, account, new BigDecimal("4000000"));

        accountService.transfer(newKey(), account, other, new BigDecimal("4000000")); // 받은 4백만을 세면 한도를 넘는다
        entityManager.flush();

        assertThat(balanceOf(jdbcClient, other)).isEqualTo("4000000");
    }

    @Test
    void 처리_도중_한국_자정을_넘긴_이체는_한도를_검사한_날짜로_기록된다() {
        // 한국 11-17 23:59:59.999 에 이체를 시작해, 처리하는 사이 11-18 00:00 이 된다
        // 한도 검사와 전표 기록이 시계를 따로 읽으면, 11-17 한도로 검사한 500만 원이 11-18 전표로 남는다
        String from = accountService.open("홍길동").accountNumber();
        String to = accountService.open("김철수").accountNumber();
        accountService.deposit(newKey(), from, new BigDecimal("6000000"));
        Instant beforeMidnight = Instant.parse("2026-11-17T14:59:59.999Z"); // 한국 11-17 23:59:59.999
        Instant midnight = Instant.parse("2026-11-17T15:00:00Z"); // 한국 11-18 00:00
        // 시계를 두 번 읽는 구현이면 두 번째 값(midnight)이 전표 시각이 된다. 한 번만 읽으면 다음 이체의 시각으로 남는다
        // 맨 앞 값은 멱등 기록(created_at)이 먼저 읽는다(레슨 9). 이체 처리는 그다음 값부터 읽는다
        clock.thenReturn(beforeMidnight, beforeMidnight, midnight);

        accountService.transfer(newKey(), from, to, new BigDecimal("5000000"));
        entityManager.flush();

        assertThat(lastTransferPostedAt(from)).isEqualTo(beforeMidnight);
        // 한국 11-18 에 새로 보내는 이체는 11-18 한도를 처음부터 쓴다
        accountService.transfer(newKey(), from, to, new BigDecimal("1000000"));
        entityManager.flush();
        assertThat(balanceOf(jdbcClient, to)).isEqualTo("6000000");
    }

    @Test
    void 처리_도중_한국_자정을_넘겨도_시작한_날의_한도로_검사한다() {
        // 반대 방향: 전표 시각을 먼저 읽고 한도를 나중에 읽는 구현이면 11-18 한도(0원 사용)로 검사해 통과시킨다
        String from = accountService.open("홍길동").accountNumber();
        String to = accountService.open("김철수").accountNumber();
        accountService.deposit(newKey(), from, new BigDecimal("10000000"));
        insertTransfer(from, to, "4000000", "2026-11-17T10:00:00Z"); // 한국 11-17 19:00 에 이미 400만 원
        // 맨 앞 값은 멱등 기록이 읽는다(위 테스트 참고)
        clock.thenReturn(
                Instant.parse("2026-11-17T14:59:59.999Z"),
                Instant.parse("2026-11-17T14:59:59.999Z"),
                Instant.parse("2026-11-17T15:00:00Z"));

        assertRejected(
                () -> accountService.transfer(newKey(), from, to, new BigDecimal("2000000")),
                ErrorCode.DAILY_TRANSFER_LIMIT_EXCEEDED);
    }

    private Instant lastTransferPostedAt(String accountNumber) {
        return jdbcClient
                .sql("SELECT e.posted_at FROM journal_entries e JOIN journal_lines l ON l.journal_entry_id = e.id"
                        + " WHERE e.entry_type = 'TRANSFER'"
                        + " AND l.account_id = (SELECT id FROM accounts WHERE account_number = :no)"
                        + " ORDER BY e.id DESC LIMIT 1")
                .param("no", accountNumber)
                .query(java.time.OffsetDateTime.class)
                .single()
                .toInstant();
    }

    // 지난 이체를 원하는 시각으로 원장에만 넣는다. 잔액을 바꾸지 않아 이체할 돈을 따로 입금하지 않아도 된다
    // 차대가 맞는 전표라 V4 트리거도 통과한다(테스트 트랜잭션이 롤백돼 커밋 검사는 돌지 않는다)
    private void insertTransfer(String from, String to, String amount, String postedAt) {
        entityManager.flush();
        long entryId = jdbcClient
                .sql("INSERT INTO journal_entries (entry_type, posted_at)"
                        + " VALUES ('TRANSFER', CAST(:at AS TIMESTAMPTZ)) RETURNING id")
                .param("at", postedAt)
                .query(Long.class)
                .single();
        for (String[] line : new String[][] {{from, "DEBIT"}, {to, "CREDIT"}}) {
            jdbcClient
                    .sql("INSERT INTO journal_lines (journal_entry_id, ledger_account, account_id, side, amount)"
                            + " VALUES (:entry, 'CUSTOMER_DEPOSIT',"
                            + " (SELECT id FROM accounts WHERE account_number = :no), :side, CAST(:amount AS NUMERIC))")
                    .param("entry", entryId)
                    .param("no", line[0])
                    .param("side", line[1])
                    .param("amount", amount)
                    .update();
        }
    }

    // 상태 변경 서비스는 ③에서 만든다. 그 전까지 SQL 로 바꾼다
    // 영속성 컨텍스트에 남은 계좌(개설·입금 때 읽은 것)는 SQL 변경을 모른다. 비우지 않으면 락 조회가 옛 상태를 돌려준다
    private void changeStatus(String accountNumber, AccountStatus status) {
        entityManager.flush();
        jdbcClient
                .sql("UPDATE accounts SET status = :status WHERE account_number = :no")
                .param("status", status.name())
                .param("no", accountNumber)
                .update();
        entityManager.clear();
    }

    // 테스트 트랜잭션 밖(NOT_SUPPORTED)에서 쓴다. auto-commit 이 꺼져 있어 트랜잭션으로 감싸야 커밋된다(TestAccounts 참고)
    private void changeStatusCommitted(String accountNumber, AccountStatus status) {
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> jdbcClient
                .sql("UPDATE accounts SET status = :status WHERE account_number = :no")
                .param("status", status.name())
                .param("no", accountNumber)
                .update());
    }

    private List<String> journalLinesOf(String accountNumber) {
        return jdbcClient
                .sql("SELECT l.ledger_account || ':' || l.side || ':' || l.amount FROM journal_lines l"
                        + " WHERE l.journal_entry_id IN (SELECT journal_entry_id FROM journal_lines"
                        + " WHERE account_id = (SELECT id FROM accounts WHERE account_number = :no)) ORDER BY l.id")
                .param("no", accountNumber)
                .query(String.class)
                .list();
    }

    // 테스트 트랜잭션 안에서 쓴다(커밋 경로 테스트는 TestAccounts.ledgerLineCount). 원장 저장 "호출 횟수"가 아니라 원장에 실제로 남은
    // 줄을 본다. 지금은 IDENTITY 라 save 때 INSERT 가 바로 나가지만, id 전략이 바뀌어
    // 쓰기가 미뤄져도 세도록 먼저 flush 한다
    private long ledgerLinesOf(String accountNumber) {
        entityManager.flush();
        return ledgerLineCount(jdbcClient, accountNumber);
    }

    // 계좌가 없어 계좌로 셀 수 없을 때 쓴다. 공유 컨테이너에 다른 클래스가 커밋한 줄이 있어 앞뒤 차이로 본다
    private long allLedgerLines() {
        entityManager.flush();
        return jdbcClient
                .sql("SELECT COUNT(*) FROM journal_lines")
                .query(Long.class)
                .single();
    }

    private UUID latestTransactionId() {
        return jdbcClient
                .sql("SELECT public_id FROM journal_entries ORDER BY id DESC LIMIT 1")
                .query(UUID.class)
                .single();
    }
}

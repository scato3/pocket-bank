package com.pocketbank.account.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;

import com.pocketbank.CommittedAccounts;
import com.pocketbank.TestcontainersConfiguration;
import com.pocketbank.account.AccountResult;
import com.pocketbank.account.AccountStatus;
import com.pocketbank.shared.BusinessException;
import com.pocketbank.shared.ErrorCode;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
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
// @DataJpaTest 는 @Service 와 운영 ClockConfig 를 스캔하지 않아 직접 넣는다. Clock 빈은 FixedClockConfig 하나다
@Import({
    TestcontainersConfiguration.class,
    AccountService.class,
    LedgerReconciliation.class,
    AccountServiceTest.FixedClockConfig.class
})
class AccountServiceTest {

    static final Instant FIXED_NOW = Instant.parse("2026-11-17T09:00:00Z");

    @TestConfiguration
    static class FixedClockConfig {
        @Bean
        Clock clock() {
            return Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
        }
    }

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

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void 트랜잭션_밖에서_개설하면_DB에_커밋되어_다른_조회에서도_보인다() {
        // 다른 테스트는 @DataJpaTest 트랜잭션 안이라 서비스가 readOnly 여도 통과한다. 이 테스트만 실패한다
        //   (확인: readOnly = true 로 바꾸면 "cannot execute nextval() in a read-only transaction")
        // 한계: @Transactional 을 지워도 통과한다(확인함). save() 가 자기 트랜잭션으로 커밋해서다
        //   입금 + 원장 단계의 "중간 실패 시 전부 롤백" 테스트로 따로 잡는다
        String accountNumber = accountService.open("박영희").accountNumber();
        try {
            assertThat(accountRepository.findByAccountNumber(accountNumber)).isPresent();
        } finally {
            // 커밋된 데이터라 직접 지운다
            accountRepository.findByAccountNumber(accountNumber).ifPresent(accountRepository::delete);
        }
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
        assertThatThrownBy(() -> accountService.open("  "))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.errorCode())
                        .isEqualTo(ErrorCode.INVALID_OWNER_NAME));
    }

    @Test
    void 입금하면_잔액이_늘고_차변_현금_대변_고객예금_전표가_남는다() {
        String accountNumber = accountService.open("홍길동").accountNumber();

        AccountResult result = accountService.deposit(accountNumber, new BigDecimal("1000"));
        entityManager.flush();
        entityManager.clear();

        assertThat(result.balance()).isEqualByComparingTo("1000");
        long accountId = accountIdOf(accountNumber);
        assertThat(balanceOf(accountId)).isEqualTo("1000");
        assertThat(journalLinesOf(accountId)).containsExactly("CASH:DEBIT:1000", "CUSTOMER_DEPOSIT:CREDIT:1000");
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void 트랜잭션_밖에서_입금하면_잔액과_원장이_함께_커밋된다() {
        // 테스트 트랜잭션 안에서는 서비스에 @Transactional 이 없어도 통과한다. 운영처럼 서비스가 트랜잭션을 열어야 하는지 본다
        String accountNumber = accountService.open("박영희").accountNumber();
        long accountId = accountIdOf(accountNumber);
        try {
            accountService.deposit(accountNumber, new BigDecimal("1000"));

            assertThat(balanceOf(accountId)).isEqualTo("1000");
            assertThat(journalLineCountOf(accountId)).isEqualTo(1L);
        } finally {
            CommittedAccounts.delete(jdbcClient, transactionManager, accountNumber);
        }
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void 원장_저장이_실패하면_잔액도_그대로다() {
        // 한계: 이 테스트 혼자서는 @Transactional 을 지워도 통과한다(확인함). 트랜잭션이 없으면 잔액이 애초에 저장되지
        //   않아서다. 바로 위 커밋 테스트가 그 경우를 잡으므로 둘이 짝이다
        String accountNumber = accountService.open("박영희").accountNumber();
        long accountId = accountIdOf(accountNumber);
        doThrow(new IllegalStateException("원장 저장 실패"))
                .when(journalEntryRepository)
                .save(any());
        try {
            assertThatThrownBy(() -> accountService.deposit(accountNumber, new BigDecimal("1000")))
                    .isInstanceOf(IllegalStateException.class);

            assertThat(balanceOf(accountId)).isEqualTo("0");
            assertThat(journalLineCountOf(accountId)).isZero();
        } finally {
            CommittedAccounts.delete(jdbcClient, transactionManager, accountNumber);
        }
    }

    @Test
    void 원장에는_정수로_맞춘_금액을_적는다() {
        String accountNumber = accountService.open("홍길동").accountNumber();

        accountService.deposit(accountNumber, new BigDecimal("1E+3"));

        // DB 는 1E+3 도 1000 으로 저장해 DB 값으로는 구분이 안 된다. 원장 엔티티에 넘긴 값을 직접 본다
        verify(journalEntryRepository).save(argThat(entry -> entry.getLines().stream()
                .allMatch(line -> line.getAmount().scale() == 0
                        && line.getAmount().toPlainString().equals("1000"))));
    }

    @Test
    void 거부된_금액이면_원장을_쓰지_않는다() {
        String accountNumber = accountService.open("홍길동").accountNumber();

        assertThatThrownBy(() -> accountService.deposit(accountNumber, new BigDecimal("100.5")))
                .isInstanceOfSatisfying(
                        BusinessException.class, e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.INVALID_AMOUNT));

        assertThat(ledgerLinesOf(accountNumber)).isZero();
    }

    @Test
    void 잔액_한도를_넘는_입금이면_원장을_쓰지_않는다() {
        String accountNumber = accountService.open("홍길동").accountNumber();
        accountService.deposit(accountNumber, new BigDecimal("9999999999999999999"));

        assertThatThrownBy(() -> accountService.deposit(accountNumber, BigDecimal.ONE))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.errorCode())
                        .isEqualTo(ErrorCode.BALANCE_LIMIT_EXCEEDED));

        assertThat(ledgerLinesOf(accountNumber)).isEqualTo(1L); // 첫 입금분만
    }

    @Test
    void 없는_계좌에는_입금할_수_없다() {
        long linesBefore = allLedgerLines();
        assertThatThrownBy(() -> accountService.deposit("100-9999999999", new BigDecimal("1000")))
                .isInstanceOfSatisfying(
                        BusinessException.class, e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.ACCOUNT_NOT_FOUND));

        assertThat(allLedgerLines()).isEqualTo(linesBefore);
    }

    @Test
    void 출금하면_잔액이_줄고_차변_고객예금_대변_현금_전표가_남는다() {
        String accountNumber = accountService.open("홍길동").accountNumber();
        accountService.deposit(accountNumber, new BigDecimal("1000"));

        AccountResult result = accountService.withdraw(accountNumber, new BigDecimal("300"));
        entityManager.flush();
        entityManager.clear();

        assertThat(result.balance()).isEqualByComparingTo("700");
        long accountId = accountIdOf(accountNumber);
        assertThat(balanceOf(accountId)).isEqualTo("700");
        assertThat(journalLinesOf(accountId))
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
        long accountId = accountIdOf(accountNumber);
        try {
            accountService.deposit(accountNumber, new BigDecimal("1000"));
            accountService.withdraw(accountNumber, new BigDecimal("300"));

            assertThat(balanceOf(accountId)).isEqualTo("700");
            assertThat(journalLineCountOf(accountId)).isEqualTo(2L);
            assertThat(ledgerReconciliation.findAccountsWithBalanceMismatch()).doesNotContain(accountNumber);
        } finally {
            CommittedAccounts.delete(jdbcClient, transactionManager, accountNumber);
        }
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void 출금_원장_저장이_실패하면_잔액도_그대로다() {
        String accountNumber = accountService.open("박영희").accountNumber();
        long accountId = accountIdOf(accountNumber);
        try {
            accountService.deposit(accountNumber, new BigDecimal("1000"));
            doThrow(new IllegalStateException("원장 저장 실패"))
                    .when(journalEntryRepository)
                    .save(any());

            assertThatThrownBy(() -> accountService.withdraw(accountNumber, new BigDecimal("300")))
                    .isInstanceOf(IllegalStateException.class);

            assertThat(balanceOf(accountId)).isEqualTo("1000");
            assertThat(journalLineCountOf(accountId)).isEqualTo(1L); // 입금분만
        } finally {
            CommittedAccounts.delete(jdbcClient, transactionManager, accountNumber);
        }
    }

    @Test
    void 잔액보다_큰_출금은_INSUFFICIENT_BALANCE이고_원장을_쓰지_않는다() {
        String accountNumber = accountService.open("홍길동").accountNumber();
        accountService.deposit(accountNumber, new BigDecimal("1000"));

        assertThatThrownBy(() -> accountService.withdraw(accountNumber, new BigDecimal("1001")))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.errorCode())
                        .isEqualTo(ErrorCode.INSUFFICIENT_BALANCE));

        assertThat(ledgerLinesOf(accountNumber)).isEqualTo(1L); // 입금분만
    }

    @Test
    void 없는_계좌에서는_출금할_수_없다() {
        long linesBefore = allLedgerLines();
        assertThatThrownBy(() -> accountService.withdraw("100-9999999999", new BigDecimal("1000")))
                .isInstanceOfSatisfying(
                        BusinessException.class, e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.ACCOUNT_NOT_FOUND));

        assertThat(allLedgerLines()).isEqualTo(linesBefore);
    }

    @Test
    void 이체하면_보내는_계좌는_줄고_받는_계좌는_늘고_전표가_하나_남는다() {
        String from = accountService.open("홍길동").accountNumber();
        String to = accountService.open("김철수").accountNumber();
        accountService.deposit(from, new BigDecimal("1000"));

        AccountResult result = accountService.transfer(from, to, new BigDecimal("300"));
        entityManager.flush();
        entityManager.clear();

        assertThat(result.accountNumber()).isEqualTo(from); // 보내는 계좌의 결과를 돌려준다
        assertThat(result.balance()).isEqualByComparingTo("700");
        assertThat(balanceOf(accountIdOf(from))).isEqualTo("700");
        assertThat(balanceOf(accountIdOf(to))).isEqualTo("300");
        assertThat(journalLinesOf(accountIdOf(to)))
                .containsExactly("CUSTOMER_DEPOSIT:DEBIT:300", "CUSTOMER_DEPOSIT:CREDIT:300");
    }

    @Test
    void 같은_계좌로는_이체할_수_없다() {
        String account = accountService.open("홍길동").accountNumber();
        accountService.deposit(account, new BigDecimal("1000"));

        assertThatThrownBy(() -> accountService.transfer(account, account, new BigDecimal("300")))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.errorCode())
                        .isEqualTo(ErrorCode.SAME_ACCOUNT_TRANSFER));

        assertThat(ledgerLinesOf(account)).isEqualTo(1L); // 입금분만
    }

    @Test
    void 잔액보다_큰_이체는_INSUFFICIENT_BALANCE이고_두_계좌_모두_그대로다() {
        String from = accountService.open("홍길동").accountNumber();
        String to = accountService.open("김철수").accountNumber();
        accountService.deposit(from, new BigDecimal("1000"));

        assertThatThrownBy(() -> accountService.transfer(from, to, new BigDecimal("1001")))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.errorCode())
                        .isEqualTo(ErrorCode.INSUFFICIENT_BALANCE));

        assertThat(ledgerLinesOf(from)).isEqualTo(1L); // 입금분만
        assertThat(ledgerLinesOf(to)).isZero();
        assertThat(balanceOf(accountIdOf(from))).isEqualTo("1000");
        assertThat(balanceOf(accountIdOf(to))).isEqualTo("0");
    }

    @Test
    void 없는_계좌와는_이체할_수_없다() {
        String account = accountService.open("홍길동").accountNumber();
        accountService.deposit(account, new BigDecimal("1000"));

        // 100-0000000000 은 발급되지 않는 번호(시퀀스는 1부터)라 먼저 잠그는 쪽이 없는 경우도 탄다
        for (String[] pair : new String[][] {{account, "100-9999999999"}, {"100-0000000000", account}}) {
            assertThatThrownBy(() -> accountService.transfer(pair[0], pair[1], new BigDecimal("300")))
                    .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.errorCode())
                            .isEqualTo(ErrorCode.ACCOUNT_NOT_FOUND));
        }
        assertThat(ledgerLinesOf(account)).isEqualTo(1L); // 입금분만
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void 받는_계좌가_한도를_넘으면_이미_줄인_보내는_계좌도_롤백된다() {
        // 보내는 쪽 withdraw 가 끝난 뒤 받는 쪽 deposit 에서 실패하는 유일한 경로. 커밋 경로라야 롤백을 확인할 수 있다
        String from = accountService.open("홍길동").accountNumber();
        String to = accountService.open("김철수").accountNumber();
        try {
            accountService.deposit(from, new BigDecimal("1000"));
            accountService.deposit(to, new BigDecimal("9999999999999999999"));

            assertThatThrownBy(() -> accountService.transfer(from, to, BigDecimal.ONE))
                    .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.errorCode())
                            .isEqualTo(ErrorCode.BALANCE_LIMIT_EXCEEDED));

            assertThat(balanceOf(accountIdOf(from))).isEqualTo("1000");
            assertThat(balanceOf(accountIdOf(to))).isEqualTo("9999999999999999999");
            assertThat(journalLineCountOf(accountIdOf(from))).isEqualTo(1L); // 입금분만
        } finally {
            CommittedAccounts.delete(jdbcClient, transactionManager, from);
            CommittedAccounts.delete(jdbcClient, transactionManager, to);
        }
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void 이체_원장_저장이_실패하면_두_계좌_모두_그대로다() {
        String from = accountService.open("홍길동").accountNumber();
        String to = accountService.open("김철수").accountNumber();
        try {
            accountService.deposit(from, new BigDecimal("1000"));
            doThrow(new IllegalStateException("원장 저장 실패"))
                    .when(journalEntryRepository)
                    .save(any());

            assertThatThrownBy(() -> accountService.transfer(from, to, new BigDecimal("300")))
                    .isInstanceOf(IllegalStateException.class);

            assertThat(balanceOf(accountIdOf(from))).isEqualTo("1000");
            assertThat(balanceOf(accountIdOf(to))).isEqualTo("0");
            assertThat(journalLineCountOf(accountIdOf(to))).isZero();
        } finally {
            CommittedAccounts.delete(jdbcClient, transactionManager, from);
            CommittedAccounts.delete(jdbcClient, transactionManager, to);
        }
    }

    @Test
    void 정지_계좌에서_출금하면_ACCOUNT_SUSPENDED이고_원장을_쓰지_않는다() {
        String account = accountService.open("홍길동").accountNumber();
        accountService.deposit(account, new BigDecimal("1000"));
        changeStatus(account, AccountStatus.SUSPENDED);

        assertRejected(() -> accountService.withdraw(account, new BigDecimal("300")), ErrorCode.ACCOUNT_SUSPENDED);

        assertThat(ledgerLinesOf(account)).isEqualTo(1L); // 입금분만
        assertThat(balanceOf(accountIdOf(account))).isEqualTo("1000");
    }

    @Test
    void 정지_계좌로_입금과_이체_받기는_된다() {
        String suspended = accountService.open("홍길동").accountNumber();
        String sender = accountService.open("김철수").accountNumber();
        accountService.deposit(sender, new BigDecimal("1000"));
        changeStatus(suspended, AccountStatus.SUSPENDED);

        accountService.deposit(suspended, new BigDecimal("100"));
        accountService.transfer(sender, suspended, new BigDecimal("300"));
        entityManager.flush();

        assertThat(balanceOf(accountIdOf(suspended))).isEqualTo("400");
        assertThat(balanceOf(accountIdOf(sender))).isEqualTo("700");
    }

    @Test
    void 정지_계좌에서_이체를_보내면_ACCOUNT_SUSPENDED이고_두_계좌_모두_그대로다() {
        String from = accountService.open("홍길동").accountNumber();
        String to = accountService.open("김철수").accountNumber();
        accountService.deposit(from, new BigDecimal("1000"));
        changeStatus(from, AccountStatus.SUSPENDED);

        assertRejected(() -> accountService.transfer(from, to, new BigDecimal("300")), ErrorCode.ACCOUNT_SUSPENDED);

        assertThat(ledgerLinesOf(from)).isEqualTo(1L); // 입금분만
        assertThat(ledgerLinesOf(to)).isZero();
        assertThat(balanceOf(accountIdOf(from))).isEqualTo("1000");
        assertThat(balanceOf(accountIdOf(to))).isEqualTo("0");
    }

    @Test
    void 해지_계좌로_입금하면_ACCOUNT_CLOSED이고_원장을_쓰지_않는다() {
        String account = accountService.open("홍길동").accountNumber();
        changeStatus(account, AccountStatus.CLOSED);

        // flush 까지 해야 DB 제약(해지 계좌 잔액 0원) 위반도 여기서 드러난다
        assertRejected(
                () -> {
                    accountService.deposit(account, new BigDecimal("1000"));
                    entityManager.flush();
                },
                ErrorCode.ACCOUNT_CLOSED);

        assertThat(ledgerLinesOf(account)).isZero();
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED) // 커밋 경로라야 보내는 계좌 차감이 롤백됐는지 확인할 수 있다
    void 해지_계좌로_이체하면_TRANSFER_RECEIVER_CLOSED이고_보내는_계좌도_롤백된다() {
        String from = accountService.open("홍길동").accountNumber();
        String closed = accountService.open("김철수").accountNumber();
        try {
            accountService.deposit(from, new BigDecimal("1000"));
            changeStatusCommitted(closed, AccountStatus.CLOSED);

            assertRejected(
                    () -> accountService.transfer(from, closed, new BigDecimal("300")),
                    ErrorCode.TRANSFER_RECEIVER_CLOSED);

            assertThat(balanceOf(accountIdOf(from))).isEqualTo("1000");
            assertThat(journalLineCountOf(accountIdOf(from))).isEqualTo(1L); // 입금분만
        } finally {
            CommittedAccounts.delete(jdbcClient, transactionManager, from);
            CommittedAccounts.delete(jdbcClient, transactionManager, closed);
        }
    }

    @Test
    void 받는_계좌가_해지됐으면_보내는_계좌_잔액보다_먼저_알린다() {
        // 잔액 부족을 먼저 알리면 고객이 금액을 고쳐 다시 보낸 뒤에야 받는 계좌가 해지된 걸 안다
        String from = accountService.open("홍길동").accountNumber();
        String closed = accountService.open("김철수").accountNumber();
        changeStatus(closed, AccountStatus.CLOSED);

        assertRejected(
                () -> accountService.transfer(from, closed, new BigDecimal("300")), ErrorCode.TRANSFER_RECEIVER_CLOSED);
    }

    @Test
    void 보내는_계좌가_정지되고_받는_계좌가_해지됐으면_보내는_계좌_상태를_먼저_알린다() {
        String from = accountService.open("홍길동").accountNumber();
        String closed = accountService.open("김철수").accountNumber();
        accountService.deposit(from, new BigDecimal("1000"));
        changeStatus(from, AccountStatus.SUSPENDED);
        changeStatus(closed, AccountStatus.CLOSED);

        assertRejected(() -> accountService.transfer(from, closed, new BigDecimal("300")), ErrorCode.ACCOUNT_SUSPENDED);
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

    // 테스트 트랜잭션 밖(NOT_SUPPORTED)에서 쓴다. auto-commit 이 꺼져 있어 트랜잭션으로 감싸야 커밋된다(CommittedAccounts 참고)
    private void changeStatusCommitted(String accountNumber, AccountStatus status) {
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> jdbcClient
                .sql("UPDATE accounts SET status = :status WHERE account_number = :no")
                .param("status", status.name())
                .param("no", accountNumber)
                .update());
    }

    private static void assertRejected(ThrowingCallable call, ErrorCode expected) {
        assertThatThrownBy(call).isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.errorCode())
                .isEqualTo(expected));
    }

    private List<String> journalLinesOf(long accountId) {
        return jdbcClient
                .sql("SELECT l.ledger_account || ':' || l.side || ':' || l.amount FROM journal_lines l"
                        + " WHERE l.journal_entry_id IN (SELECT journal_entry_id FROM journal_lines"
                        + " WHERE account_id = :id) ORDER BY l.id")
                .param("id", accountId)
                .query(String.class)
                .list();
    }

    private long accountIdOf(String accountNumber) {
        return jdbcClient
                .sql("SELECT id FROM accounts WHERE account_number = :no")
                .param("no", accountNumber)
                .query(Long.class)
                .single();
    }

    private String balanceOf(long accountId) {
        return jdbcClient
                .sql("SELECT balance::text FROM accounts WHERE id = :id")
                .param("id", accountId)
                .query(String.class)
                .single();
    }

    // 테스트 트랜잭션 안에서 쓴다(커밋 경로 테스트는 journalLineCountOf). 원장 저장 "호출 횟수"가 아니라 원장에 실제로 남은
    // 줄을 본다. 고객예금 줄만 계좌를 가리킨다. 지금은 IDENTITY 라 save 때 INSERT 가 바로 나가지만, id 전략이 바뀌어
    // 쓰기가 미뤄져도 세도록 먼저 flush 한다
    private long ledgerLinesOf(String accountNumber) {
        entityManager.flush();
        return journalLineCountOf(accountIdOf(accountNumber));
    }

    // 계좌가 없어 계좌로 셀 수 없을 때 쓴다. 공유 컨테이너에 다른 클래스가 커밋한 줄이 있어 앞뒤 차이로 본다
    private long allLedgerLines() {
        entityManager.flush();
        return jdbcClient
                .sql("SELECT COUNT(*) FROM journal_lines")
                .query(Long.class)
                .single();
    }

    private long journalLineCountOf(long accountId) {
        return jdbcClient
                .sql("SELECT COUNT(*) FROM journal_lines WHERE account_id = :id")
                .param("id", accountId)
                .query(Long.class)
                .single();
    }
}

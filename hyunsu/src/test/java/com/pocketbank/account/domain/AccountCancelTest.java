package com.pocketbank.account.domain;

import static com.pocketbank.TestAccounts.balanceOf;
import static com.pocketbank.TestIdempotencyKeys.newKey;
import static com.pocketbank.shared.BusinessErrorAssertions.assertRejected;
import static org.assertj.core.api.Assertions.assertThat;

import com.pocketbank.TestcontainersConfiguration;
import com.pocketbank.account.TransactionResult;
import com.pocketbank.shared.ErrorCode;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

// 거래 취소(레슨 8a 사용자 결정): 입금·출금·이체를 한국 날짜로 당일만 전액 취소한다. 이체는 보낸 계좌만 취소한다
// 취소로 돈이 나가거나 들어오는 계좌에는 보통 거래와 같은 상태·잔액 규칙을 쓴다
// AccountServiceTest 와 같은 시계 구성을 쓴다. 그 클래스가 이미 커서 취소만 여기에 모았다(스파이 빈이 없어 컨텍스트는 따로 뜬다)
@DataJpaTest
@Import({
    TestcontainersConfiguration.class,
    AccountService.class,
    DailyTransferLimit.class,
    IdempotencyStore.class,
    LedgerReconciliation.class,
    AccountServiceTest.StepClockConfig.class
})
class AccountCancelTest {

    // 한국 시각 2026-11-17 18:00
    private static final Instant NOW = AccountServiceTest.FIXED_NOW;

    @Autowired
    StepClock clock;

    @Autowired
    AccountService accountService;

    @Autowired
    EntityManager entityManager;

    @Autowired
    JdbcClient jdbcClient;

    @Autowired
    LedgerReconciliation ledgerReconciliation;

    @AfterEach
    void 시계_되돌리기() {
        clock.reset(NOW);
    }

    @Test
    void 입금을_취소하면_잔액이_돌아가고_원전표는_취소됨_역분개_전표가_남는다() {
        String account = openWith("1000");
        UUID depositId = lastTransactionOf(account);

        TransactionResult result = accountService.cancel(newKey(), account, depositId);
        entityManager.flush();

        assertThat(result.account().balance()).isEqualByComparingTo("0");
        // 취소도 새 거래(역분개 전표)다. 이번 거래번호와 취소한 원거래 번호를 따로 알려 준다
        assertThat(result.originalTransactionId()).isEqualTo(depositId);
        assertThat(result.transactionId()).isEqualTo(reversalOf(depositId)).isNotEqualTo(depositId);
        assertThat(balanceOf(jdbcClient, account)).isEqualTo("0");
        assertThat(statusOf(depositId)).isEqualTo("REVERSED");
        assertThat(reversalLinesOf(depositId)).containsExactly("CASH:CREDIT:1000", "CUSTOMER_DEPOSIT:DEBIT:1000");
        assertThat(ledgerReconciliation.findAccountsWithBalanceMismatch()).doesNotContain(account);
    }

    @Test
    void 출금을_취소하면_돈이_다시_들어온다() {
        String account = openWith("1000");
        accountService.withdraw(newKey(), account, new BigDecimal("300"));

        TransactionResult result = accountService.cancel(newKey(), account, lastTransactionOf(account));
        entityManager.flush();

        assertThat(result.account().balance()).isEqualByComparingTo("1000");
        assertThat(balanceOf(jdbcClient, account)).isEqualTo("1000");
        assertThat(ledgerReconciliation.findAccountsWithBalanceMismatch()).doesNotContain(account);
    }

    @Test
    void 이체를_취소하면_보낸_계좌로_돌아오고_받은_계좌에서_빠진다() {
        String sender = openWith("1000");
        String receiver = openWith("0");
        accountService.transfer(newKey(), sender, receiver, new BigDecimal("200"));

        TransactionResult result = accountService.cancel(newKey(), sender, lastTransactionOf(sender));
        entityManager.flush();

        assertThat(result.account().accountNumber()).isEqualTo(sender);
        assertThat(balanceOf(jdbcClient, sender)).isEqualTo("1000");
        assertThat(balanceOf(jdbcClient, receiver)).isEqualTo("0");
        assertThat(ledgerReconciliation.findAccountsWithBalanceMismatch()).doesNotContain(sender, receiver);
    }

    @Test
    void 취소한_이체는_그날_한도에서_빠진다() {
        // 사용자 결정: 이체를 취소하면 그날 한도를 돌려준다. 한도는 500만 원(application.yml)
        String sender = openWith("10000000");
        String receiver = openWith("0");
        accountService.transfer(newKey(), sender, receiver, new BigDecimal("5000000"));
        accountService.cancel(newKey(), sender, lastTransactionOf(sender));

        accountService.transfer(newKey(), sender, receiver, new BigDecimal("5000000"));
        entityManager.flush();

        assertThat(balanceOf(jdbcClient, sender)).isEqualTo("5000000");
        assertThat(balanceOf(jdbcClient, receiver)).isEqualTo("5000000");
    }

    @Test
    void 받은_계좌는_이체를_취소할_수_없다() {
        // 받은 쪽이 되돌리면 남이 보낸 돈을 돌려보내는 일이 된다(사용자 결정: 보낸 계좌만)
        String sender = openWith("1000");
        String receiver = openWith("0");
        accountService.transfer(newKey(), sender, receiver, new BigDecimal("200"));
        UUID transferId = lastTransactionOf(sender);

        assertRejected(
                () -> accountService.cancel(newKey(), receiver, transferId), ErrorCode.TRANSACTION_NOT_CANCELABLE);
        assertThat(statusOf(transferId)).isEqualTo("POSTED");
    }

    @Test
    void 받은_계좌가_돈을_이미_썼으면_받은_계좌_사정이라고만_알리고_두_계좌는_그대로다() {
        // 받은 계좌의 오류(잔액 부족)를 그대로 내보내면 보낸 사람은 자기 계좌 문제로 읽고, 상대 잔액도 새어 나간다(사용자 결정)
        String sender = openWith("1000");
        String receiver = openWith("0");
        accountService.transfer(newKey(), sender, receiver, new BigDecimal("200"));
        UUID transferId = lastTransactionOf(sender);
        accountService.withdraw(newKey(), receiver, new BigDecimal("150"));

        assertRejected(
                () -> accountService.cancel(newKey(), sender, transferId),
                ErrorCode.TRANSFER_CANCEL_REJECTED_BY_RECEIVER);
        assertThat(balanceOf(jdbcClient, sender)).isEqualTo("800");
        assertThat(balanceOf(jdbcClient, receiver)).isEqualTo("50");
        assertThat(statusOf(transferId)).isEqualTo("POSTED");
    }

    @Test
    void 받은_계좌가_정지됐어도_받은_계좌_사정이라고만_알린다() {
        String sender = openWith("1000");
        String receiver = openWith("0");
        accountService.transfer(newKey(), sender, receiver, new BigDecimal("200"));
        UUID transferId = lastTransactionOf(sender);
        accountService.suspend(receiver);

        assertRejected(
                () -> accountService.cancel(newKey(), sender, transferId),
                ErrorCode.TRANSFER_CANCEL_REJECTED_BY_RECEIVER);
    }

    @Test
    void 해지된_계좌의_출금은_취소할_수_없다() {
        // 출금 취소는 돈이 들어오는 거래다. 해지 계좌는 입금도 막는다
        String account = openWith("100");
        accountService.withdraw(newKey(), account, new BigDecimal("100"));
        UUID withdrawalId = lastTransactionOf(account);
        accountService.close(account);

        assertRejected(() -> accountService.cancel(newKey(), account, withdrawalId), ErrorCode.ACCOUNT_CLOSED);
    }

    @Test
    void 다른_계좌의_거래나_없는_거래는_TRANSACTION_NOT_FOUND() {
        // 남의 거래가 있는지도 알려 주지 않는다
        String mine = openWith("1000");
        String other = openWith("1000");
        UUID othersDeposit = lastTransactionOf(other);

        assertRejected(() -> accountService.cancel(newKey(), mine, othersDeposit), ErrorCode.TRANSACTION_NOT_FOUND);
        assertRejected(() -> accountService.cancel(newKey(), mine, UUID.randomUUID()), ErrorCode.TRANSACTION_NOT_FOUND);
    }

    @Test
    void 한국_날짜가_바뀌면_취소할_수_없다() {
        String account = openWith("1000"); // 한국 11-17 18:00
        UUID depositId = lastTransactionOf(account);
        clock.reset(Instant.parse("2026-11-17T15:00:00Z")); // 한국 11-18 00:00

        assertRejected(() -> accountService.cancel(newKey(), account, depositId), ErrorCode.CANCEL_PERIOD_EXPIRED);
        assertThat(statusOf(depositId)).isEqualTo("POSTED");
    }

    @Test
    void UTC_날짜가_달라도_한국_날짜가_같으면_취소된다() {
        clock.reset(Instant.parse("2026-11-16T15:00:00Z")); // 한국 11-17 00:00, UTC 로는 11-16
        String account = openWith("1000");
        UUID depositId = lastTransactionOf(account);
        clock.reset(Instant.parse("2026-11-17T14:59:59Z")); // 한국 11-17 23:59:59

        accountService.cancel(newKey(), account, depositId);

        assertThat(statusOf(depositId)).isEqualTo("REVERSED");
    }

    @Test
    void 입금된_돈을_이미_썼으면_INSUFFICIENT_BALANCE이고_그대로다() {
        String account = openWith("1000");
        UUID depositId = lastTransactionOf(account);
        accountService.withdraw(newKey(), account, new BigDecimal("500"));

        assertRejected(() -> accountService.cancel(newKey(), account, depositId), ErrorCode.INSUFFICIENT_BALANCE);
        assertThat(statusOf(depositId)).isEqualTo("POSTED");
        assertThat(balanceOf(jdbcClient, account)).isEqualTo("500");
    }

    @Test
    void 정지_계좌의_입금은_취소할_수_없다() {
        // 입금 취소는 돈이 나가는 거래다. 정지 계좌는 나가는 돈을 막는다(사용자 결정: 보통 거래와 같은 규칙)
        String account = openWith("1000");
        UUID depositId = lastTransactionOf(account);
        accountService.suspend(account);

        assertRejected(() -> accountService.cancel(newKey(), account, depositId), ErrorCode.ACCOUNT_SUSPENDED);
    }

    @Test
    void 이미_취소한_거래와_취소_전표는_다시_취소할_수_없다() {
        String account = openWith("1000");
        UUID depositId = lastTransactionOf(account);
        accountService.cancel(newKey(), account, depositId);
        entityManager.flush();
        UUID reversalId = lastTransactionOf(account);

        assertRejected(
                () -> accountService.cancel(newKey(), account, depositId), ErrorCode.TRANSACTION_ALREADY_CANCELED);
        assertRejected(
                () -> accountService.cancel(newKey(), account, reversalId), ErrorCode.TRANSACTION_NOT_CANCELABLE);
    }

    private String openWith(String amount) {
        String account = accountService.open("홍길동").accountNumber();
        if (new BigDecimal(amount).signum() > 0) {
            accountService.deposit(newKey(), account, new BigDecimal(amount));
        }
        return account;
    }

    // 계좌의 가장 최근 거래번호(밖에 내보내는 public_id)
    private UUID lastTransactionOf(String accountNumber) {
        entityManager.flush();
        return jdbcClient
                .sql("SELECT public_id FROM journal_entries WHERE id = (SELECT MAX(journal_entry_id) FROM journal_lines"
                        + " WHERE account_id = (SELECT id FROM accounts WHERE account_number = :no))")
                .param("no", accountNumber)
                .query(UUID.class)
                .single();
    }

    private String statusOf(UUID transactionId) {
        entityManager.flush();
        return jdbcClient
                .sql("SELECT status FROM journal_entries WHERE public_id = :id")
                .param("id", transactionId)
                .query(String.class)
                .single();
    }

    private List<String> reversalLinesOf(UUID originalTransactionId) {
        return jdbcClient
                .sql("SELECT l.ledger_account || ':' || l.side || ':' || l.amount FROM journal_lines l"
                        + " JOIN journal_entries e ON e.id = l.journal_entry_id"
                        + " WHERE e.reversal_of = (SELECT id FROM journal_entries WHERE public_id = :id) ORDER BY l.id")
                .param("id", originalTransactionId)
                .query(String.class)
                .list();
    }

    private UUID reversalOf(UUID originalTransactionId) {
        return jdbcClient
                .sql("SELECT public_id FROM journal_entries"
                        + " WHERE reversal_of = (SELECT id FROM journal_entries WHERE public_id = :original)")
                .param("original", originalTransactionId)
                .query(UUID.class)
                .single();
    }
}

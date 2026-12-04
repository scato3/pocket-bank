package com.pocketbank.account.domain;

import static com.pocketbank.TestAccounts.balanceOf;
import static com.pocketbank.TestAccounts.idOf;
import static com.pocketbank.TestIdempotencyKeys.newKey;
import static com.pocketbank.account.domain.AccountFixtures.openWith;
import static com.pocketbank.shared.BusinessErrorAssertions.assertRejected;
import static org.assertj.core.api.Assertions.assertThat;

import com.pocketbank.TestAccounts;
import com.pocketbank.TestcontainersConfiguration;
import com.pocketbank.account.TransactionResult;
import com.pocketbank.shared.ErrorCode;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

// 거래 취소: 입금·출금·이체를 한국 날짜로 당일만 전액 취소한다(이체는 보낸 계좌만)
@DataJpaTest
@Import({
    TestcontainersConfiguration.class,
    AccountService.class,
    DailyTransferLimit.class,
    IdempotencyStore.class,
    LedgerReconciliation.class,
    BusinessCalendar.class,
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
        String account = openWith(accountService, "1000");
        UUID depositId = lastTransactionOf(account);

        TransactionResult result = accountService.cancel(newKey(), account, depositId);
        entityManager.flush();

        assertThat(result.account().balance()).isEqualByComparingTo("0");
        assertThat(result.originalTransactionId()).isEqualTo(depositId);
        assertThat(result.transactionId()).isEqualTo(reversalOf(depositId)).isNotEqualTo(depositId);
        assertThat(balanceOf(jdbcClient, account)).isEqualTo("0");
        assertThat(statusOf(depositId)).isEqualTo("REVERSED");
        assertThat(reversalLinesOf(depositId)).containsExactly("CASH:CREDIT:1000", "CUSTOMER_DEPOSIT:DEBIT:1000");
        assertThat(ledgerReconciliation.findMismatchedAccountIds()).doesNotContain(idOf(jdbcClient, account));
    }

    @Test
    void 역분개_전표는_취소한_때의_영업일을_회계일로_받고_원전표의_회계일은_그대로다() {
        String account = openWith(accountService, "1000");
        UUID depositId = lastTransactionOf(account);
        LocalDate depositDay = accountingDateOf(depositId);
        jdbcClient
                .sql("UPDATE business_day SET business_date = DATE '2000-01-05'")
                .update();

        TransactionResult result = accountService.cancel(newKey(), account, depositId);
        entityManager.flush();

        assertThat(accountingDateOf(result.transactionId())).isEqualTo(LocalDate.of(2000, 1, 5));
        assertThat(accountingDateOf(depositId)).isEqualTo(depositDay).isNotEqualTo(LocalDate.of(2000, 1, 5));
    }

    @Test
    void 출금을_취소하면_돈이_다시_들어온다() {
        String account = openWith(accountService, "1000");
        accountService.withdraw(newKey(), account, new BigDecimal("300"));

        TransactionResult result = accountService.cancel(newKey(), account, lastTransactionOf(account));
        entityManager.flush();

        assertThat(result.account().balance()).isEqualByComparingTo("1000");
        assertThat(balanceOf(jdbcClient, account)).isEqualTo("1000");
        assertThat(ledgerReconciliation.findMismatchedAccountIds()).doesNotContain(idOf(jdbcClient, account));
    }

    @Test
    void 이체를_취소하면_보낸_계좌로_돌아오고_받은_계좌에서_빠진다() {
        String sender = openWith(accountService, "1000");
        String receiver = openWith(accountService, "0");
        accountService.transfer(newKey(), sender, receiver, new BigDecimal("200"));

        TransactionResult result = accountService.cancel(newKey(), sender, lastTransactionOf(sender));
        entityManager.flush();

        assertThat(result.account().accountNumber()).isEqualTo(sender);
        assertThat(balanceOf(jdbcClient, sender)).isEqualTo("1000");
        assertThat(balanceOf(jdbcClient, receiver)).isEqualTo("0");
        assertThat(ledgerReconciliation.findMismatchedAccountIds())
                .doesNotContain(idOf(jdbcClient, sender), idOf(jdbcClient, receiver));
    }

    @Test
    void 취소한_이체는_그날_한도에서_빠진다() {
        // 한도 500만 원(application.yml)
        String sender = openWith(accountService, "10000000");
        String receiver = openWith(accountService, "0");
        accountService.transfer(newKey(), sender, receiver, new BigDecimal("5000000"));
        accountService.cancel(newKey(), sender, lastTransactionOf(sender));

        accountService.transfer(newKey(), sender, receiver, new BigDecimal("5000000"));
        entityManager.flush();

        assertThat(balanceOf(jdbcClient, sender)).isEqualTo("5000000");
        assertThat(balanceOf(jdbcClient, receiver)).isEqualTo("5000000");
    }

    @Test
    void 받은_계좌는_이체를_취소할_수_없다() {
        String sender = openWith(accountService, "1000");
        String receiver = openWith(accountService, "0");
        accountService.transfer(newKey(), sender, receiver, new BigDecimal("200"));
        UUID transferId = lastTransactionOf(sender);

        assertRejected(
                () -> accountService.cancel(newKey(), receiver, transferId), ErrorCode.TRANSACTION_NOT_CANCELABLE);
        assertThat(statusOf(transferId)).isEqualTo("POSTED");
    }

    @Test
    void 받은_계좌가_돈을_이미_썼으면_받은_계좌_사정이라고만_알리고_두_계좌는_그대로다() {
        String sender = openWith(accountService, "1000");
        String receiver = openWith(accountService, "0");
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
        String sender = openWith(accountService, "1000");
        String receiver = openWith(accountService, "0");
        accountService.transfer(newKey(), sender, receiver, new BigDecimal("200"));
        UUID transferId = lastTransactionOf(sender);
        accountService.suspend(receiver);

        assertRejected(
                () -> accountService.cancel(newKey(), sender, transferId),
                ErrorCode.TRANSFER_CANCEL_REJECTED_BY_RECEIVER);
    }

    @Test
    void 해지된_계좌의_출금은_취소할_수_없다() {
        String account = openWith(accountService, "100");
        accountService.withdraw(newKey(), account, new BigDecimal("100"));
        UUID withdrawalId = lastTransactionOf(account);
        accountService.close(account);

        assertRejected(() -> accountService.cancel(newKey(), account, withdrawalId), ErrorCode.ACCOUNT_CLOSED);
    }

    @Test
    void 다른_계좌의_거래나_없는_거래는_TRANSACTION_NOT_FOUND() {
        String mine = openWith(accountService, "1000");
        String other = openWith(accountService, "1000");
        UUID othersDeposit = lastTransactionOf(other);

        assertRejected(() -> accountService.cancel(newKey(), mine, othersDeposit), ErrorCode.TRANSACTION_NOT_FOUND);
        assertRejected(() -> accountService.cancel(newKey(), mine, UUID.randomUUID()), ErrorCode.TRANSACTION_NOT_FOUND);
    }

    @Test
    void 한국_날짜가_바뀌면_취소할_수_없다() {
        String account = openWith(accountService, "1000"); // 한국 11-17 18:00
        UUID depositId = lastTransactionOf(account);
        clock.reset(Instant.parse("2026-11-17T15:00:00Z")); // 한국 11-18 00:00

        assertRejected(() -> accountService.cancel(newKey(), account, depositId), ErrorCode.CANCEL_PERIOD_EXPIRED);
        assertThat(statusOf(depositId)).isEqualTo("POSTED");
    }

    @Test
    void UTC_날짜가_달라도_한국_날짜가_같으면_취소된다() {
        clock.reset(Instant.parse("2026-11-16T15:00:00Z")); // 한국 11-17 00:00, UTC 로는 11-16
        String account = openWith(accountService, "1000");
        UUID depositId = lastTransactionOf(account);
        clock.reset(Instant.parse("2026-11-17T14:59:59Z")); // 한국 11-17 23:59:59

        accountService.cancel(newKey(), account, depositId);

        assertThat(statusOf(depositId)).isEqualTo("REVERSED");
    }

    @Test
    void 입금된_돈을_이미_썼으면_INSUFFICIENT_BALANCE이고_그대로다() {
        String account = openWith(accountService, "1000");
        UUID depositId = lastTransactionOf(account);
        accountService.withdraw(newKey(), account, new BigDecimal("500"));

        assertRejected(() -> accountService.cancel(newKey(), account, depositId), ErrorCode.INSUFFICIENT_BALANCE);
        assertThat(statusOf(depositId)).isEqualTo("POSTED");
        assertThat(balanceOf(jdbcClient, account)).isEqualTo("500");
    }

    @Test
    void 정지_계좌의_입금은_취소할_수_없다() {
        String account = openWith(accountService, "1000");
        UUID depositId = lastTransactionOf(account);
        accountService.suspend(account);

        assertRejected(() -> accountService.cancel(newKey(), account, depositId), ErrorCode.ACCOUNT_SUSPENDED);
    }

    @Test
    void 이미_취소한_거래와_취소_전표는_다시_취소할_수_없다() {
        String account = openWith(accountService, "1000");
        UUID depositId = lastTransactionOf(account);
        accountService.cancel(newKey(), account, depositId);
        entityManager.flush();
        UUID reversalId = lastTransactionOf(account);

        assertRejected(
                () -> accountService.cancel(newKey(), account, depositId), ErrorCode.TRANSACTION_ALREADY_CANCELED);
        assertRejected(
                () -> accountService.cancel(newKey(), account, reversalId), ErrorCode.TRANSACTION_NOT_CANCELABLE);
    }

    private LocalDate accountingDateOf(UUID transactionId) {
        return jdbcClient
                .sql("SELECT accounting_date FROM journal_entries WHERE public_id = :id")
                .param("id", transactionId)
                .query(LocalDate.class)
                .single();
    }

    private UUID lastTransactionOf(String accountNumber) {
        entityManager.flush();
        return TestAccounts.lastTransactionOf(jdbcClient, accountNumber);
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

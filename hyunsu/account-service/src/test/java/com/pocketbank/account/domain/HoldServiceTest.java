package com.pocketbank.account.domain;

import static com.pocketbank.TestAccounts.balanceOf;
import static com.pocketbank.TestAccounts.idOf;
import static com.pocketbank.TestIdempotencyKeys.newKey;
import static com.pocketbank.account.domain.AccountFixtures.openWith;
import static com.pocketbank.shared.BusinessErrorAssertions.assertRejected;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.pocketbank.TestAccounts;
import com.pocketbank.account.HoldResult;
import com.pocketbank.account.HoldStatus;
import com.pocketbank.shared.ErrorCode;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

// 지급 보류: 묶기 → 확정(잔액 차감 + 전표) / 해제. 보류 번호로 멱등하다
@DataJpaTest
@Import(AccountDomainTestConfig.class)
class HoldServiceTest {

    @Autowired
    AccountService accountService;

    @Autowired
    HoldService holdService;

    @Autowired
    LedgerReconciliation ledgerReconciliation;

    @Autowired
    EntityManager entityManager;

    @Autowired
    JdbcClient jdbcClient;

    @Test
    void 묶으면_지급_가능_잔액만_줄고_잔액과_원장은_그대로다() {
        String account = openWith(accountService, "1000");

        HoldResult result = holdService.place(UUID.randomUUID(), account, new BigDecimal("700"));

        assertThat(result.status()).isEqualTo(HoldStatus.HELD);
        assertThat(result.amount()).isEqualByComparingTo("700");
        assertThat(balance(account)).isEqualTo("1000");
        assertThat(heldAmount(account)).isEqualTo("700");
        assertThat(entryTypes(account)).containsExactly("DEPOSIT");
    }

    @Test
    void 묶은_돈은_출금에_쓸_수_없다() {
        String account = openWith(accountService, "1000");
        hold(account, "700");

        assertRejected(
                () -> accountService.withdraw(newKey(), account, new BigDecimal("500")),
                ErrorCode.INSUFFICIENT_BALANCE);
        accountService.withdraw(newKey(), account, new BigDecimal("300"));
        assertThat(balance(account)).isEqualTo("700");
    }

    @Test
    void 묶은_돈은_당행_이체와_입금_취소에도_쓸_수_없다() {
        String account = openWith(accountService, "1000");
        String other = openWith(accountService, "0");
        UUID depositId = TestAccounts.lastTransactionOf(flushed(), account);
        hold(account, "700");

        assertRejected(
                () -> accountService.transfer(newKey(), account, other, new BigDecimal("500")),
                ErrorCode.INSUFFICIENT_BALANCE);
        assertRejected(() -> accountService.cancel(newKey(), account, depositId), ErrorCode.INSUFFICIENT_BALANCE);
    }

    @Test
    void 확정하면_잔액이_줄고_타행환_미결제_전표가_남는다() {
        String account = openWith(accountService, "1000");
        UUID holdId = hold(account, "700");

        HoldResult result = holdService.settle(holdId);
        entityManager.flush();

        assertThat(result.status()).isEqualTo(HoldStatus.SETTLED);
        assertThat(balance(account)).isEqualTo("300");
        assertThat(heldAmount(account)).isEqualTo("0");
        assertThat(interbankLines(account))
                .containsExactly("CUSTOMER_DEPOSIT:DEBIT:700", "INTERBANK_PAYABLE:CREDIT:700");
        assertThat(ledgerReconciliation.findMismatchedAccountIds()).doesNotContain(idOf(jdbcClient, account));
        assertThat(ledgerReconciliation.findHoldMismatchedAccountIds()).doesNotContain(idOf(jdbcClient, account));
    }

    @Test
    void 해제하면_보류만_풀리고_원장은_그대로다() {
        String account = openWith(accountService, "1000");
        UUID holdId = hold(account, "700");

        holdService.release(holdId);
        entityManager.flush();

        assertThat(balance(account)).isEqualTo("1000");
        assertThat(heldAmount(account)).isEqualTo("0");
        assertThat(entryTypes(account)).containsExactly("DEPOSIT");
    }

    @Test
    void 같은_보류_번호로_다시_묶어도_한_번만_묶는다() {
        String account = openWith(accountService, "1000");
        UUID holdId = UUID.randomUUID();

        holdService.place(holdId, account, new BigDecimal("700"));
        HoldResult again = holdService.place(holdId, account, new BigDecimal("700"));

        assertThat(again.status()).isEqualTo(HoldStatus.HELD);
        assertThat(heldAmount(account)).isEqualTo("700");
    }

    @Test
    void 같은_보류_번호로_다른_금액이_오면_거부한다() {
        String account = openWith(accountService, "1000");
        UUID holdId = hold(account, "700");

        assertRejected(
                () -> holdService.place(holdId, account, new BigDecimal("100")), ErrorCode.IDEMPOTENCY_KEY_REUSED);
    }

    @Test
    void 확정과_해제는_다시_불러도_한_번만_반영되고_반대로는_바뀌지_않는다() {
        String account = openWith(accountService, "1000");
        UUID settled = hold(account, "300");
        UUID released = hold(account, "200");
        holdService.settle(settled);
        holdService.release(released);

        holdService.settle(settled);
        holdService.release(released);
        entityManager.flush();

        assertThat(balance(account)).isEqualTo("700");
        assertThat(heldAmount(account)).isEqualTo("0");
        assertThat(interbankLines(account)).hasSize(2);
        assertThatThrownBy(() -> holdService.release(settled)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> holdService.settle(released)).isInstanceOf(IllegalStateException.class);
    }

    // 거부된 호출은 테스트 트랜잭션 안에서 엔티티 값을 바꾼 채 남는다. 그래서 거부는 테스트마다 하나만 본다
    @Test
    void 묶인_돈은_당행_이체_한도에_들어간다() {
        String account = openWith(accountService, "6000000");
        String other = openWith(accountService, "0");
        hold(account, "4000000"); // 한도 500만

        assertRejected(
                () -> accountService.transfer(newKey(), account, other, new BigDecimal("1500000")),
                ErrorCode.DAILY_TRANSFER_LIMIT_EXCEEDED);
    }

    @Test
    void 묶인_돈은_다음_보류의_한도에_들어간다() {
        String account = openWith(accountService, "6000000");
        hold(account, "4000000");

        assertRejected(() -> hold(account, "1500000"), ErrorCode.DAILY_TRANSFER_LIMIT_EXCEEDED);
    }

    @Test
    void 해제한_보류는_한도를_돌려준다() {
        String account = openWith(accountService, "6000000");
        String other = openWith(accountService, "0");
        holdService.release(hold(account, "4000000"));

        accountService.transfer(newKey(), account, other, new BigDecimal("1500000"));

        assertThat(balance(other)).isEqualTo("1500000");
    }

    @Test
    void 정지된_계좌는_묶을_수_없지만_묶인_돈은_확정된다() {
        String account = openWith(accountService, "1000");
        UUID holdId = hold(account, "700");
        accountService.suspend(account);

        holdService.settle(holdId);
        entityManager.flush();

        assertThat(balance(account)).isEqualTo("300");
        assertRejected(() -> hold(account, "100"), ErrorCode.ACCOUNT_SUSPENDED);
    }

    @Test
    void 확정된_타행_송금_전표는_취소_API로_되돌릴_수_없다() {
        String account = openWith(accountService, "1000");
        holdService.settle(hold(account, "700"));
        UUID entryId = TestAccounts.lastTransactionOf(flushed(), account);

        assertRejected(() -> accountService.cancel(newKey(), account, entryId), ErrorCode.TRANSACTION_NOT_CANCELABLE);
    }

    @Test
    void 묶기_전에_무효로_남기면_그_번호로는_묶을_수_없다() {
        String account = openWith(accountService, "1000");
        UUID holdId = UUID.randomUUID();

        HoldResult voided = holdService.voidHold(holdId);

        assertThat(voided.status()).isEqualTo(HoldStatus.VOIDED);
        assertThat(voided.amount()).isNull();
        assertRejected(() -> holdService.place(holdId, account, new BigDecimal("700")), ErrorCode.HOLD_VOIDED);
        assertThat(heldAmount(account)).isEqualTo("0");
        assertThat(holdService.voidHold(holdId).status()).isEqualTo(HoldStatus.VOIDED);
    }

    @Test
    void 이미_묶인_보류는_무효로_바꾸지_않고_그대로_돌려준다() {
        String account = openWith(accountService, "1000");
        UUID holdId = hold(account, "700");

        HoldResult result = holdService.voidHold(holdId);

        assertThat(result.status()).isEqualTo(HoldStatus.HELD);
        assertThat(result.amount()).isEqualByComparingTo("700");
        assertThat(heldAmount(account)).isEqualTo("700");
    }

    @Test
    void 무효_기록은_풀어도_그대로고_확정할_수는_없다() {
        UUID holdId = UUID.randomUUID();
        holdService.voidHold(holdId);

        assertThat(holdService.release(holdId).status()).isEqualTo(HoldStatus.VOIDED);
        assertThatThrownBy(() -> holdService.settle(holdId)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void 오래_묶인_보류_번호만_돌려준다() {
        String account = openWith(accountService, "1000");
        UUID held = hold(account, "100");
        UUID settled = hold(account, "100");
        holdService.settle(settled);
        UUID voided = UUID.randomUUID();
        holdService.voidHold(voided);
        entityManager.flush();

        assertThat(holdService.findHeldBefore(java.time.Instant.now().plusSeconds(60)))
                .contains(held)
                .doesNotContain(settled, voided);
        assertThat(holdService.findHeldBefore(java.time.Instant.now().minusSeconds(60)))
                .doesNotContain(held);
    }

    private UUID hold(String account, String amount) {
        return holdService
                .place(UUID.randomUUID(), account, new BigDecimal(amount))
                .holdId();
    }

    private JdbcClient flushed() {
        entityManager.flush();
        return jdbcClient;
    }

    private String balance(String account) {
        entityManager.flush();
        return balanceOf(jdbcClient, account);
    }

    private String heldAmount(String account) {
        entityManager.flush();
        return jdbcClient
                .sql("SELECT held_amount::text FROM accounts WHERE account_number = :no")
                .param("no", account)
                .query(String.class)
                .single();
    }

    private List<String> entryTypes(String account) {
        entityManager.flush();
        return jdbcClient
                .sql("SELECT e.entry_type FROM journal_entries e JOIN journal_lines l ON l.journal_entry_id = e.id"
                        + " WHERE l.account_id = (SELECT id FROM accounts WHERE account_number = :no) ORDER BY e.id")
                .param("no", account)
                .query(String.class)
                .list();
    }

    private List<String> interbankLines(String account) {
        return jdbcClient
                .sql("SELECT l.ledger_account || ':' || l.side || ':' || l.amount FROM journal_lines l"
                        + " WHERE l.journal_entry_id IN (SELECT e.id FROM journal_entries e"
                        + " JOIN journal_lines c ON c.journal_entry_id = e.id"
                        + " WHERE e.entry_type = 'INTERBANK_TRANSFER'"
                        + " AND c.account_id = (SELECT id FROM accounts WHERE account_number = :no))"
                        + " ORDER BY l.id")
                .param("no", account)
                .query(String.class)
                .list();
    }
}

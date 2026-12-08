package com.pocketbank.account.domain;

import static com.pocketbank.TestAccounts.balanceOf;
import static com.pocketbank.TestAccounts.idOf;
import static com.pocketbank.TestIdempotencyKeys.newKey;
import static com.pocketbank.account.domain.AccountFixtures.openWith;
import static com.pocketbank.shared.BusinessErrorAssertions.assertRejected;
import static org.assertj.core.api.Assertions.assertThat;

import com.pocketbank.TestAccounts;
import com.pocketbank.account.IdempotencyKey;
import com.pocketbank.account.InterbankTransferOutcome;
import com.pocketbank.account.InterbankTransferRequested;
import com.pocketbank.account.InterbankTransferResult;
import com.pocketbank.account.InterbankTransferStatus;
import com.pocketbank.account.OpenInterbankTransfer;
import com.pocketbank.shared.ErrorCode;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

// 타행 송금의 계정계 쪽: 보류 → 결과 반영(성공 확정·실패 해제·결과 모름 유지)
@DataJpaTest
@Import(AccountDomainTestConfig.class)
class InterbankTransferServiceTest {

    @Autowired
    AccountService accountService;

    @Autowired
    InterbankTransferService interbankTransferService;

    @Autowired
    LedgerReconciliation ledgerReconciliation;

    @Autowired
    EntityManager entityManager;

    @Autowired
    JdbcClient jdbcClient;

    @Test
    void 송금을_요청하면_돈을_보류만_하고_잔액과_원장은_그대로다() {
        String account = openWith(accountService, "1000");

        InterbankTransferResult result = request(account, "700");

        assertThat(result.status()).isEqualTo(InterbankTransferStatus.PENDING);
        assertThat(result.balance()).isEqualByComparingTo("1000");
        assertThat(result.availableBalance()).isEqualByComparingTo("300");
        assertThat(heldAmount(account)).isEqualTo("700");
        assertThat(entryTypes(account)).containsExactly("DEPOSIT");
    }

    @Test
    void 보류한_돈은_출금에_쓸_수_없다() {
        String account = openWith(accountService, "1000");
        request(account, "700");

        assertRejected(
                () -> accountService.withdraw(newKey(), account, new BigDecimal("500")),
                ErrorCode.INSUFFICIENT_BALANCE);
        accountService.withdraw(newKey(), account, new BigDecimal("300"));
        assertThat(balance(account)).isEqualTo("700");
    }

    @Test
    void 보류한_돈은_당행_이체와_입금_취소에도_쓸_수_없다() {
        String account = openWith(accountService, "1000");
        String other = openWith(accountService, "0");
        UUID depositId = TestAccounts.lastTransactionOf(flushed(jdbcClient), account);
        request(account, "700");

        assertRejected(
                () -> accountService.transfer(newKey(), account, other, new BigDecimal("500")),
                ErrorCode.INSUFFICIENT_BALANCE);
        assertRejected(() -> accountService.cancel(newKey(), account, depositId), ErrorCode.INSUFFICIENT_BALANCE);
    }

    @Test
    void 성공하면_보류가_확정돼_잔액이_줄고_타행환_미결제_전표가_남는다() {
        String account = openWith(accountService, "1000");
        InterbankTransferResult requested = request(account, "700");

        InterbankTransferResult result = interbankTransferService.completeInterbankTransfer(
                requested.transactionId(), InterbankTransferOutcome.SUCCEEDED);
        entityManager.flush();

        assertThat(result.status()).isEqualTo(InterbankTransferStatus.SUCCEEDED);
        assertThat(balance(account)).isEqualTo("300");
        assertThat(heldAmount(account)).isEqualTo("0");
        assertThat(interbankLines(account))
                .containsExactly("CUSTOMER_DEPOSIT:DEBIT:700", "INTERBANK_PAYABLE:CREDIT:700");
        assertThat(ledgerReconciliation.findMismatchedAccountIds()).doesNotContain(idOf(jdbcClient, account));
    }

    @Test
    void 실패하면_보류만_풀리고_원장은_그대로다() {
        String account = openWith(accountService, "1000");
        InterbankTransferResult requested = request(account, "700");

        interbankTransferService.completeInterbankTransfer(requested.transactionId(), InterbankTransferOutcome.FAILED);
        entityManager.flush();

        assertThat(balance(account)).isEqualTo("1000");
        assertThat(heldAmount(account)).isEqualTo("0");
        assertThat(entryTypes(account)).containsExactly("DEPOSIT");
    }

    @Test
    void 결과를_모르면_보류를_유지하고_나중에_온_결과로_닫는다() {
        String account = openWith(accountService, "1000");
        InterbankTransferResult requested = request(account, "700");

        InterbankTransferResult unknown = interbankTransferService.completeInterbankTransfer(
                requested.transactionId(), InterbankTransferOutcome.UNKNOWN);
        entityManager.flush();

        assertThat(unknown.status()).isEqualTo(InterbankTransferStatus.UNKNOWN);
        assertThat(heldAmount(account)).isEqualTo("700");
        assertThat(balance(account)).isEqualTo("1000");

        interbankTransferService.completeInterbankTransfer(
                requested.transactionId(), InterbankTransferOutcome.SUCCEEDED);
        entityManager.flush();

        assertThat(balance(account)).isEqualTo("300");
        assertThat(heldAmount(account)).isEqualTo("0");
    }

    @Test
    void 끝난_송금에_다른_결과가_와도_보류를_다시_건드리지_않는다() {
        String account = openWith(accountService, "1000");
        InterbankTransferResult requested = request(account, "700");
        interbankTransferService.completeInterbankTransfer(
                requested.transactionId(), InterbankTransferOutcome.SUCCEEDED);

        InterbankTransferResult late = interbankTransferService.completeInterbankTransfer(
                requested.transactionId(), InterbankTransferOutcome.FAILED);
        interbankTransferService.completeInterbankTransfer(
                requested.transactionId(), InterbankTransferOutcome.SUCCEEDED);
        entityManager.flush();

        assertThat(late.status()).isEqualTo(InterbankTransferStatus.SUCCEEDED);
        assertThat(balance(account)).isEqualTo("300");
        assertThat(heldAmount(account)).isEqualTo("0");
        assertThat(interbankLines(account)).hasSize(2);
    }

    @Test
    void 같은_멱등키로_다시_요청하면_보류를_한_번만_하고_같은_송금을_돌려준다() {
        String account = openWith(accountService, "1000");
        IdempotencyKey key = newKey();

        InterbankTransferRequested first = interbankTransferService.requestInterbankTransfer(
                key, account, "088", "100-0000000001", new BigDecimal("700"));
        InterbankTransferRequested second = interbankTransferService.requestInterbankTransfer(
                key, account, "088", "100-0000000001", new BigDecimal("700"));

        assertThat(first.created()).isTrue();
        assertThat(second.created()).isFalse();
        assertThat(second.transfer().transactionId()).isEqualTo(first.transfer().transactionId());
        assertThat(heldAmount(account)).isEqualTo("700");
    }

    // 거부된 호출은 테스트 트랜잭션 안에서 엔티티 값을 바꾼 채 남는다. 그래서 거부는 테스트마다 하나만 본다
    @Test
    void 보류_중인_타행_송금은_당행_이체_한도에_들어간다() {
        String account = openWith(accountService, "6000000");
        String other = openWith(accountService, "0");
        request(account, "4000000"); // 한도 500만

        assertRejected(
                () -> accountService.transfer(newKey(), account, other, new BigDecimal("1500000")),
                ErrorCode.DAILY_TRANSFER_LIMIT_EXCEEDED);
    }

    @Test
    void 보류_중인_타행_송금은_다음_타행_송금_한도에_들어간다() {
        String account = openWith(accountService, "6000000");
        request(account, "4000000");

        assertRejected(() -> request(account, "1500000"), ErrorCode.DAILY_TRANSFER_LIMIT_EXCEEDED);
    }

    @Test
    void 실패한_타행_송금은_한도를_돌려준다() {
        String account = openWith(accountService, "6000000");
        String other = openWith(accountService, "0");
        InterbankTransferResult requested = request(account, "4000000");
        interbankTransferService.completeInterbankTransfer(requested.transactionId(), InterbankTransferOutcome.FAILED);

        accountService.transfer(newKey(), account, other, new BigDecimal("1500000"));

        assertThat(balance(other)).isEqualTo("1500000");
    }

    @Test
    void 타행_송금_전표는_취소_API로_되돌릴_수_없다() {
        String account = openWith(accountService, "1000");
        InterbankTransferResult requested = request(account, "700");
        interbankTransferService.completeInterbankTransfer(
                requested.transactionId(), InterbankTransferOutcome.SUCCEEDED);
        UUID entryId = TestAccounts.lastTransactionOf(flushed(jdbcClient), account);

        assertRejected(() -> accountService.cancel(newKey(), account, entryId), ErrorCode.TRANSACTION_NOT_CANCELABLE);
    }

    @Test
    void 다른_계좌의_송금은_조회되지_않는다() {
        String account = openWith(accountService, "1000");
        String other = openWith(accountService, "0");
        InterbankTransferResult requested = request(account, "700");

        assertThat(interbankTransferService
                        .interbankTransfer(account, requested.transactionId())
                        .status())
                .isEqualTo(InterbankTransferStatus.PENDING);
        assertRejected(
                () -> interbankTransferService.interbankTransfer(other, requested.transactionId()),
                ErrorCode.TRANSACTION_NOT_FOUND);
    }

    @Test
    void 끝나지_않은_송금만_요청이_오래된_순으로_찾는다() {
        String account = openWith(accountService, "1000");
        UUID pending = request(account, "100").transactionId();
        UUID unknown = request(account, "100").transactionId();
        UUID review = request(account, "100").transactionId();
        UUID done = request(account, "100").transactionId();
        interbankTransferService.completeInterbankTransfer(unknown, InterbankTransferOutcome.UNKNOWN);
        interbankTransferService.markInterbankTransferForReview(review);
        interbankTransferService.completeInterbankTransfer(done, InterbankTransferOutcome.SUCCEEDED);
        entityManager.flush();

        List<UUID> open = interbankTransferService
                .findOpenInterbankTransfers(Instant.now().plusSeconds(1))
                .stream()
                .map(OpenInterbankTransfer::transactionId)
                .toList();

        assertThat(open).containsSubsequence(pending, unknown, review).doesNotContain(done);
        assertThat(interbankTransferService.findOpenInterbankTransfers(
                        Instant.now().minusSeconds(60)))
                .extracting(OpenInterbankTransfer::transactionId)
                .doesNotContain(pending);
    }

    @Test
    void 수동_확인_송금이_백_건_넘게_쌓여도_새_송금은_조회_대상에_들어간다() {
        String account = openWith(accountService, "1000");
        entityManager.flush();
        jdbcClient
                .sql("INSERT INTO interbank_transfers (public_id, account_id, to_bank_code, to_account_number, amount,"
                        + " status, requested_at)"
                        + " SELECT gen_random_uuid(), :accountId, '088', '100-0000000001', 1, 'MANUAL_REVIEW',"
                        + " now() - interval '1 day' FROM generate_series(1, 100)")
                .param("accountId", idOf(jdbcClient, account))
                .update();
        UUID fresh = request(account, "100").transactionId();
        entityManager.flush();

        assertThat(interbankTransferService.findOpenInterbankTransfers(
                        Instant.now().plusSeconds(1)))
                .extracting(OpenInterbankTransfer::transactionId)
                .contains(fresh);
    }

    @Test
    void 끝난_송금은_수동_확인으로_넘기지_않고_이미_넘긴_송금은_다시_알리지_않는다() {
        String account = openWith(accountService, "1000");
        UUID done = request(account, "100").transactionId();
        UUID open = request(account, "100").transactionId();
        interbankTransferService.completeInterbankTransfer(done, InterbankTransferOutcome.FAILED);

        assertThat(interbankTransferService.markInterbankTransferForReview(done))
                .isFalse();
        assertThat(interbankTransferService.markInterbankTransferForReview(open))
                .isTrue();
        assertThat(interbankTransferService.markInterbankTransferForReview(open))
                .isFalse();
        interbankTransferService.completeInterbankTransfer(open, InterbankTransferOutcome.UNKNOWN);
        assertThat(interbankTransferService.interbankTransfer(account, open).status())
                .isEqualTo(InterbankTransferStatus.MANUAL_REVIEW);
        assertThat(interbankTransferService.interbankTransfer(account, done).status())
                .isEqualTo(InterbankTransferStatus.FAILED);
    }

    private InterbankTransferResult request(String account, String amount) {
        return interbankTransferService
                .requestInterbankTransfer(newKey(), account, "088", "100-0000000001", new BigDecimal(amount))
                .transfer();
    }

    private JdbcClient flushed(JdbcClient client) {
        entityManager.flush();
        return client;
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

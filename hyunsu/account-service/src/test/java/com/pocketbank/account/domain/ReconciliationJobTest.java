package com.pocketbank.account.domain;

import static com.pocketbank.TestAccounts.idOf;
import static com.pocketbank.account.domain.AccountFixtures.open;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

// 대사는 DB 의 모든 계좌를 본다. 커밋하는 다른 테스트는 원장과 잔액을 함께 바꿔 불일치 계좌를 남기지 않으므로 건수를 정확히 본다
@DataJpaTest
@Import(AccountDomainTestConfig.class)
@ExtendWith(OutputCaptureExtension.class)
class ReconciliationJobTest {

    @Autowired
    AccountService accountService;

    @Autowired
    LedgerReconciliation ledgerReconciliation;

    @Autowired
    TrialBalance trialBalance;

    @Autowired
    BatchReadTransaction batchReadTransaction;

    @Autowired
    EntityManager entityManager;

    @Autowired
    JdbcClient jdbcClient;

    final AccountAlerts alerts = mock(AccountAlerts.class);

    @Test
    void 원장_없이_잔액만_바뀐_계좌가_있으면_건수를_알리고_로그에는_id만_남긴다(CapturedOutput output) {
        String accountNumber = open(accountService);
        entityManager.flush();
        jdbcClient
                .sql("UPDATE accounts SET balance = 5000 WHERE account_number = :no")
                .param("no", accountNumber)
                .update();

        job(trialBalance, ledgerReconciliation).run();

        verify(alerts).reportLedgerMismatch(1);
        assertThat(output.getOut())
                .contains("ledger balance mismatch count=1 accountIds=[" + idOf(jdbcClient, accountNumber) + "]")
                .doesNotContain(accountNumber);
    }

    @Test
    void 보류_금액이_송금_건과_어긋난_계좌가_있으면_건수를_알리고_로그에는_id만_남긴다(CapturedOutput output) {
        String accountNumber = open(accountService);
        entityManager.flush();
        jdbcClient
                .sql("UPDATE accounts SET balance = 1000, held_amount = 300 WHERE account_number = :no")
                .param("no", accountNumber)
                .update();

        job(trialBalance, ledgerReconciliation).run();

        verify(alerts).reportHoldMismatch(1);
        assertThat(output.getOut())
                .contains("hold mismatch count=1 accountIds=[" + idOf(jdbcClient, accountNumber) + "]")
                .doesNotContain(accountNumber);
    }

    @Test
    void 원장과_잔액이_맞으면_알리지_않는다() {
        open(accountService);
        entityManager.flush();

        job(trialBalance, ledgerReconciliation).run();

        verify(alerts, never()).reportLedgerMismatch(anyInt());
        verify(alerts, never()).reportUnbalancedJournalEntries(anyInt());
    }

    @Test
    void 매일_대사는_마지막_마감_뒤_불균형_전표_건수를_알리고_로그에는_전표_id만_남긴다(CapturedOutput output) {
        TrialBalance unbalanced = mock(TrialBalance.class);
        when(unbalanced.findUnbalancedEntryIdsSinceLastClosing()).thenReturn(List.of(41L, 42L));

        job(unbalanced, ledgerReconciliation).run();

        verify(alerts).reportUnbalancedJournalEntries(2);
        assertThat(output.getOut()).contains("journal entries unbalanced count=2 entryIds=[41, 42]");
    }

    // 시산표 쿼리 자체는 TrialBalanceTest 가 본다
    @Test
    void 전수_대사는_시산표가_맞지_않으면_합계를_남기고_불균형_전표_건수를_알린다(CapturedOutput output) {
        TrialBalance unbalanced = mock(TrialBalance.class);
        when(unbalanced.compute())
                .thenReturn(new TrialBalance.Sheet(List.of(
                        new TrialBalance.Row("CASH", new BigDecimal("100"), BigDecimal.ZERO, new BigDecimal("100")))));
        when(unbalanced.findUnbalancedEntryIds()).thenReturn(List.of(41L, 42L));

        job(unbalanced, ledgerReconciliation).runFull();

        verify(alerts).reportUnbalancedJournalEntries(2);
        assertThat(output.getOut())
                .contains("trial balance mismatch totalDebit=100 totalCredit=0")
                .contains("journal entries unbalanced count=2 entryIds=[41, 42]")
                .contains("ledger reconciliation ok");
    }

    @Test
    void 전수_대사는_시산표_전체_합계가_맞아도_불균형_전표가_있으면_알린다() {
        TrialBalance offsetting = mock(TrialBalance.class);
        when(offsetting.compute()).thenReturn(new TrialBalance.Sheet(List.of()));
        when(offsetting.findUnbalancedEntryIds()).thenReturn(List.of(41L, 42L));

        job(offsetting, ledgerReconciliation).runFull();

        verify(alerts).reportUnbalancedJournalEntries(2);
    }

    @Test
    void 전수_대사는_원장_없이_잔액만_바뀐_계좌를_알린다() {
        String accountNumber = open(accountService);
        entityManager.flush();
        jdbcClient
                .sql("UPDATE accounts SET balance = 5000 WHERE account_number = :no")
                .param("no", accountNumber)
                .update();

        job(trialBalance, ledgerReconciliation).runFull();

        verify(alerts).reportLedgerMismatch(1);
    }

    @Test
    void 매일_대사는_원장_전체를_다시_읽지_않는다() {
        TrialBalance trial = mock(TrialBalance.class);
        LedgerReconciliation ledger = mock(LedgerReconciliation.class);

        job(trial, ledger).run();

        verify(trial).findUnbalancedEntryIdsSinceLastClosing();
        verify(ledger).findMismatchedAccountIdsSinceLastClosing();
        verify(trial, never()).findUnbalancedEntryIds();
        verify(trial, never()).compute();
        verify(ledger, never()).findMismatchedAccountIds();
    }

    private ReconciliationJob job(TrialBalance trial, LedgerReconciliation ledger) {
        return new ReconciliationJob(
                trial,
                ledger,
                batchReadTransaction,
                alerts,
                new ReconciliationProperties(Duration.ofMinutes(2), Duration.ofMinutes(20)));
    }

    @Test
    void 불일치_id는_앞의_20개만_로그에_남기고_건수는_전부_알린다(CapturedOutput output) {
        LedgerReconciliation many = mock(LedgerReconciliation.class);
        List<Long> ids = java.util.stream.LongStream.rangeClosed(1, 25).boxed().toList();
        when(many.findMismatchedAccountIdsSinceLastClosing()).thenReturn(ids);
        when(many.findHoldMismatchedAccountIds()).thenReturn(List.of());

        job(trialBalance, many).run();

        verify(alerts).reportLedgerMismatch(25);
        assertThat(output.getOut()).contains("count=25 accountIds=" + ids.subList(0, 20));
    }

    @Test
    void 대사_상한이_잠금_시간_이상이면_앱이_뜨지_않는다() {
        assertThatThrownBy(() -> new ReconciliationProperties(Duration.ofMinutes(30), Duration.ofMinutes(20)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ReconciliationProperties(Duration.ofMinutes(2), Duration.ofHours(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ReconciliationProperties(null, Duration.ofMinutes(20)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}

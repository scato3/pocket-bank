package com.pocketbank.account.domain;

import static com.pocketbank.TestAccounts.idOf;
import static com.pocketbank.account.domain.AccountFixtures.open;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.pocketbank.shared.ErrorReporter;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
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
    EntityManager entityManager;

    @Autowired
    JdbcClient jdbcClient;

    final ErrorReporter errorReporter = mock(ErrorReporter.class);

    @Test
    void 원장_없이_잔액만_바뀐_계좌가_있으면_건수를_알리고_로그에는_id만_남긴다(CapturedOutput output) {
        String accountNumber = open(accountService);
        entityManager.flush();
        jdbcClient
                .sql("UPDATE accounts SET balance = 5000 WHERE account_number = :no")
                .param("no", accountNumber)
                .update();

        new ReconciliationJob(trialBalance, ledgerReconciliation, errorReporter).run();

        verify(errorReporter).reportLedgerMismatch(1);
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

        new ReconciliationJob(trialBalance, ledgerReconciliation, errorReporter).run();

        verify(errorReporter).reportHoldMismatch(1);
        assertThat(output.getOut())
                .contains("hold mismatch count=1 accountIds=[" + idOf(jdbcClient, accountNumber) + "]")
                .doesNotContain(accountNumber);
    }

    @Test
    void 원장과_잔액이_맞으면_알리지_않는다() {
        open(accountService);
        entityManager.flush();

        new ReconciliationJob(trialBalance, ledgerReconciliation, errorReporter).run();

        verify(errorReporter, never()).reportLedgerMismatch(anyInt());
        verify(errorReporter, never()).reportUnbalancedJournalEntries(anyInt());
    }

    // 시산표 쿼리 자체는 TrialBalanceTest 가 본다
    @Test
    void 시산표가_맞지_않으면_불균형_전표_건수를_알리고_로그에는_전표_id만_남긴다(CapturedOutput output) {
        TrialBalance unbalanced = mock(TrialBalance.class);
        when(unbalanced.compute())
                .thenReturn(new TrialBalance.Sheet(List.of(
                        new TrialBalance.Row("CASH", new BigDecimal("100"), BigDecimal.ZERO, new BigDecimal("100")))));
        when(unbalanced.findUnbalancedEntryIds()).thenReturn(List.of(41L, 42L));

        new ReconciliationJob(unbalanced, ledgerReconciliation, errorReporter).run();

        verify(errorReporter).reportUnbalancedJournalEntries(2);
        assertThat(output.getOut())
                .contains(
                        "trial balance mismatch totalDebit=100 totalCredit=0 unbalancedEntryCount=2 entryIds=[41, 42]")
                .contains("ledger reconciliation ok");
    }

    @Test
    void 시산표_전체_합계가_맞아도_불균형_전표가_있으면_알린다() {
        TrialBalance offsetting = mock(TrialBalance.class);
        when(offsetting.compute()).thenReturn(new TrialBalance.Sheet(List.of()));
        when(offsetting.findUnbalancedEntryIds()).thenReturn(List.of(41L, 42L));

        new ReconciliationJob(offsetting, ledgerReconciliation, errorReporter).run();

        verify(errorReporter).reportUnbalancedJournalEntries(2);
    }
}

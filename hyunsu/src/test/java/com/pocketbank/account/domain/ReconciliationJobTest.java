package com.pocketbank.account.domain;

import static com.pocketbank.TestAccounts.idOf;
import static com.pocketbank.account.domain.AccountFixtures.open;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.pocketbank.shared.ErrorReporter;
import jakarta.persistence.EntityManager;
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

        new ReconciliationJob(ledgerReconciliation, errorReporter).run();

        verify(errorReporter).reportLedgerMismatch(1);
        assertThat(output.getOut())
                .contains("ledger balance mismatch count=1 accountIds=[" + idOf(jdbcClient, accountNumber) + "]")
                .doesNotContain(accountNumber);
    }

    @Test
    void 원장과_잔액이_맞으면_알리지_않는다() {
        open(accountService);
        entityManager.flush();

        new ReconciliationJob(ledgerReconciliation, errorReporter).run();

        verify(errorReporter, never()).reportLedgerMismatch(anyInt());
    }
}

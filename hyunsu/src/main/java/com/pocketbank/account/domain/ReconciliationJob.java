package com.pocketbank.account.domain;

import com.pocketbank.shared.ErrorReporter;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

// 하루 한 번 시산표와 계좌 대사를 돌려, 원장 차대가 맞지 않거나 계좌 잔액·보류 금액이 어긋나면 알린다
@Component
class ReconciliationJob {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationJob.class);

    private final TrialBalance trialBalance;
    private final LedgerReconciliation ledgerReconciliation;
    private final ErrorReporter errorReporter;

    ReconciliationJob(
            TrialBalance trialBalance, LedgerReconciliation ledgerReconciliation, ErrorReporter errorReporter) {
        this.trialBalance = trialBalance;
        this.ledgerReconciliation = ledgerReconciliation;
        this.errorReporter = errorReporter;
    }

    // 쿼리마다 한 문장이라 한 시점의 스냅샷을 읽는다. 도는 중에 들어온 거래 때문에 거짓 경보가 나지 않는다
    @Scheduled(cron = "${pocketbank.reconciliation.cron}", zone = "Asia/Seoul")
    void run() {
        checkTrialBalance();
        reconcileAccounts();
        reconcileHolds();
    }

    private void checkTrialBalance() {
        TrialBalance.Sheet sheet = trialBalance.compute();
        List<Long> entryIds = trialBalance.findUnbalancedEntryIds();
        if (sheet.balanced() && entryIds.isEmpty()) {
            log.info("trial balance ok total={}", sheet.totalDebit());
            return;
        }
        log.error(
                "trial balance mismatch totalDebit={} totalCredit={} unbalancedEntryCount={} entryIds={}",
                sheet.totalDebit(),
                sheet.totalCredit(),
                entryIds.size(),
                entryIds);
        errorReporter.reportUnbalancedJournalEntries(entryIds.size());
    }

    private void reconcileAccounts() {
        List<Long> accountIds = ledgerReconciliation.findMismatchedAccountIds();
        if (accountIds.isEmpty()) {
            log.info("ledger reconciliation ok");
            return;
        }
        log.error("ledger balance mismatch count={} accountIds={}", accountIds.size(), accountIds);
        errorReporter.reportLedgerMismatch(accountIds.size());
    }

    private void reconcileHolds() {
        List<Long> accountIds = ledgerReconciliation.findHoldMismatchedAccountIds();
        if (accountIds.isEmpty()) {
            log.info("hold reconciliation ok");
            return;
        }
        log.error("hold mismatch count={} accountIds={}", accountIds.size(), accountIds);
        errorReporter.reportHoldMismatch(accountIds.size());
    }
}

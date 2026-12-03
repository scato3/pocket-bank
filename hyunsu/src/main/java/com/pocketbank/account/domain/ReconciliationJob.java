package com.pocketbank.account.domain;

import com.pocketbank.shared.ErrorReporter;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

// 원장과 계좌 잔액을 하루 한 번 맞춰 보고, 어긋난 계좌가 있으면 알린다
@Component
class ReconciliationJob {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationJob.class);

    private final LedgerReconciliation ledgerReconciliation;
    private final ErrorReporter errorReporter;

    ReconciliationJob(LedgerReconciliation ledgerReconciliation, ErrorReporter errorReporter) {
        this.ledgerReconciliation = ledgerReconciliation;
        this.errorReporter = errorReporter;
    }

    // 대사 쿼리는 한 문장이라 한 시점의 스냅샷을 읽는다. 도는 중에 들어온 거래 때문에 거짓 경보가 나지 않는다
    @Scheduled(cron = "${pocketbank.reconciliation.cron}", zone = "Asia/Seoul")
    void run() {
        List<Long> accountIds = ledgerReconciliation.findMismatchedAccountIds();
        if (accountIds.isEmpty()) {
            log.info("ledger reconciliation ok");
            return;
        }
        log.error("ledger balance mismatch count={} accountIds={}", accountIds.size(), accountIds);
        errorReporter.reportLedgerMismatch(accountIds.size());
    }
}

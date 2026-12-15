package com.pocketbank.account.domain;

import java.time.Duration;
import java.util.List;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

// 원장 차대가 맞지 않거나 계좌 잔액·보류 금액이 어긋나면 알린다
// 매일은 마지막 마감 뒤만 본다. 원장 전체를 다시 읽는 전수 대사는 주 1회 따로 돈다
@Component
@EnableConfigurationProperties(ReconciliationProperties.class)
class ReconciliationJob {

    static final String LOCK = "PT30M";
    static final String FULL_LOCK = "PT1H";
    // 불일치가 수만 건이면 로그 한 줄이 MB 가 된다. 건수는 전부 알리고 id 는 앞부분만 남긴다
    private static final int LOGGED_IDS = 20;

    private static final Logger log = LoggerFactory.getLogger(ReconciliationJob.class);

    private final TrialBalance trialBalance;
    private final LedgerReconciliation ledgerReconciliation;
    private final BatchReadTransaction batchReadTransaction;
    private final AccountAlerts alerts;
    private final Duration timeout;
    private final Duration fullTimeout;

    ReconciliationJob(
            TrialBalance trialBalance,
            LedgerReconciliation ledgerReconciliation,
            BatchReadTransaction batchReadTransaction,
            AccountAlerts alerts,
            ReconciliationProperties properties) {
        this.trialBalance = trialBalance;
        this.ledgerReconciliation = ledgerReconciliation;
        this.batchReadTransaction = batchReadTransaction;
        this.alerts = alerts;
        this.timeout = properties.timeout();
        this.fullTimeout = properties.fullTimeout();
    }

    // 쿼리마다 한 시점의 스냅샷을 읽어 도는 중에 들어온 거래로 거짓 경보가 나지 않는다. 알림(Sentry)은 트랜잭션을 닫은 뒤 보낸다
    @Scheduled(cron = "${pocketbank.reconciliation.cron}", zone = "Asia/Seoul")
    @SchedulerLock(name = "reconciliation", lockAtMostFor = LOCK)
    void run() {
        DailyResult result = batchReadTransaction.run(
                timeout,
                () -> new DailyResult(
                        trialBalance.findUnbalancedEntryIdsSinceLastClosing(),
                        ledgerReconciliation.findMismatchedAccountIdsSinceLastClosing(),
                        ledgerReconciliation.findHoldMismatchedAccountIds()));
        reportUnbalancedEntries(result.unbalancedEntryIds());
        reportMismatchedAccounts(result.mismatchedAccountIds());
        reportHoldMismatches(result.holdMismatchedAccountIds());
    }

    @Scheduled(cron = "${pocketbank.reconciliation.full-cron}", zone = "Asia/Seoul")
    @SchedulerLock(name = "full-reconciliation", lockAtMostFor = FULL_LOCK)
    void runFull() {
        FullResult result = batchReadTransaction.run(
                fullTimeout,
                () -> new FullResult(
                        trialBalance.compute(),
                        trialBalance.findUnbalancedEntryIds(),
                        ledgerReconciliation.findMismatchedAccountIds()));
        // 전표마다 차대가 맞으면 합계도 맞아, 합계가 어긋나면 아래 불균형 전표 알림이 함께 나간다. 합계는 로그로 남긴다
        if (result.sheet().balanced()) {
            log.info("trial balance ok total={}", result.sheet().totalDebit());
        } else {
            log.error(
                    "trial balance mismatch totalDebit={} totalCredit={}",
                    result.sheet().totalDebit(),
                    result.sheet().totalCredit());
        }
        reportUnbalancedEntries(result.unbalancedEntryIds());
        reportMismatchedAccounts(result.mismatchedAccountIds());
    }

    private record DailyResult(
            List<Long> unbalancedEntryIds, List<Long> mismatchedAccountIds, List<Long> holdMismatchedAccountIds) {}

    private record FullResult(
            TrialBalance.Sheet sheet, List<Long> unbalancedEntryIds, List<Long> mismatchedAccountIds) {}

    private void reportUnbalancedEntries(List<Long> entryIds) {
        if (entryIds.isEmpty()) {
            log.info("journal entries balanced");
            return;
        }
        log.error("journal entries unbalanced count={} entryIds={}", entryIds.size(), first(entryIds));
        alerts.reportUnbalancedJournalEntries(entryIds.size());
    }

    private void reportMismatchedAccounts(List<Long> accountIds) {
        if (accountIds.isEmpty()) {
            log.info("ledger reconciliation ok");
            return;
        }
        log.error("ledger balance mismatch count={} accountIds={}", accountIds.size(), first(accountIds));
        alerts.reportLedgerMismatch(accountIds.size());
    }

    private void reportHoldMismatches(List<Long> accountIds) {
        if (accountIds.isEmpty()) {
            log.info("hold reconciliation ok");
            return;
        }
        log.error("hold mismatch count={} accountIds={}", accountIds.size(), first(accountIds));
        alerts.reportHoldMismatch(accountIds.size());
    }

    private static List<Long> first(List<Long> ids) {
        return ids.subList(0, Math.min(LOGGED_IDS, ids.size()));
    }
}

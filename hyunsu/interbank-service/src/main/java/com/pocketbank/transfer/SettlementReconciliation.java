package com.pocketbank.transfer;

import java.time.Clock;
import java.time.LocalDate;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.parameters.InvalidJobParametersException;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.launch.JobExecutionAlreadyRunningException;
import org.springframework.batch.core.launch.JobInstanceAlreadyCompleteException;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.launch.JobRestartException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

// 끝나지 않은 최근 정산일의 정산 파일 대사를 오래된 날부터 돌린다. 끝난 정산일은 Spring Batch 가 다시 돌리지 않는다
// 실패한 정산일은 같은 정산일로 다시 시작하면 실패한 단계부터 잇는다
@Component
class SettlementReconciliation {

    private static final Logger log = LoggerFactory.getLogger(SettlementReconciliation.class);

    private final JobOperator jobOperator;
    private final Job settlementReconciliationJob;
    private final InterbankAlerts alerts;
    private final JdbcClient jdbcClient;
    private final Clock clock;
    private final int lookbackDays;

    SettlementReconciliation(
            JobOperator jobOperator,
            Job settlementReconciliationJob,
            InterbankAlerts alerts,
            JdbcClient jdbcClient,
            Clock clock,
            SettlementReconciliationProperties properties) {
        this.jobOperator = jobOperator;
        this.settlementReconciliationJob = settlementReconciliationJob;
        this.alerts = alerts;
        this.jdbcClient = jdbcClient;
        this.clock = clock;
        this.lookbackDays = properties.lookbackDays();
    }

    @Scheduled(cron = "${pocketbank.settlement-reconciliation.cron}", zone = SettlementFile.SETTLEMENT_ZONE_ID)
    @SchedulerLock(name = "settlement-reconciliation", lockAtMostFor = "PT30M")
    void run() {
        LocalDate today = LocalDate.now(clock.withZone(SettlementFile.SETTLEMENT_ZONE));
        for (int daysAgo = lookbackDays; daysAgo >= 1; daysAgo--) {
            LocalDate date = today.minusDays(daysAgo);
            try {
                reconcile(date);
            } catch (RuntimeException e) {
                // 실행 기록 저장 실패처럼 작업 밖에서 난 오류. 이 정산일만 실패로 알리고 다음 정산일을 돈다
                log.error("settlement reconciliation error date={}", date, e);
                alerts.reportSettlementFailed();
            }
        }
    }

    BatchStatus reconcile(LocalDate date) {
        JobParameters parameters = new JobParametersBuilder()
                .addLocalDate(SettlementReconciliationJobConfig.DATE_PARAMETER, date)
                .toJobParameters();
        try {
            JobExecution execution = jobOperator.start(settlementReconciliationJob, parameters);
            if (execution.getStatus() != BatchStatus.COMPLETED) {
                log.error("settlement reconciliation failed date={} status={}", date, execution.getStatus());
                alerts.reportSettlementFailed();
                return execution.getStatus();
            }
            if (execution
                    .getExitStatus()
                    .getExitCode()
                    .equals(SettlementReconciliationJobConfig.RECORDS_LOST.getExitCode())) {
                alerts.reportSettlementRecordsLost();
                return BatchStatus.COMPLETED;
            }
            int mismatches = jdbcClient
                    .sql("SELECT count(*) FROM settlement_mismatches WHERE settlement_date = ?")
                    .param(date)
                    .query(Integer.class)
                    .single();
            if (mismatches > 0) {
                log.error("settlement mismatch date={} count={}", date, mismatches);
                alerts.reportSettlementMismatch(mismatches);
            } else {
                log.info("settlement reconciliation ok date={}", date);
            }
            return BatchStatus.COMPLETED;
        } catch (JobInstanceAlreadyCompleteException e) {
            log.debug("settlement already reconciled date={}", date);
            return BatchStatus.COMPLETED;
        } catch (JobExecutionAlreadyRunningException e) {
            // 함정: 예약 작업 잠금으로 한 인스턴스만 돌아, 실행 중으로 남은 기록은 대개 도중에 죽은 실행이다. 그대로 두면 그날은 영영 막힌다
            log.error("settlement reconciliation still marked running date={}", date);
            alerts.reportSettlementFailed();
            return BatchStatus.STARTED;
        } catch (JobRestartException | InvalidJobParametersException e) {
            log.error("settlement reconciliation not started date={}", date, e);
            alerts.reportSettlementFailed();
            return BatchStatus.FAILED;
        }
    }
}

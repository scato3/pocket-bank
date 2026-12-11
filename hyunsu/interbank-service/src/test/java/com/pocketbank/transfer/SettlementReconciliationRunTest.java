package com.pocketbank.transfer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.launch.JobExecutionAlreadyRunningException;
import org.springframework.batch.core.launch.JobInstanceAlreadyCompleteException;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.util.unit.DataSize;

// 예약 실행이 어느 정산일을 돌리는지, 실행 중으로 남은 정산일을 알리는지 본다
class SettlementReconciliationRunTest {

    // 한국 시각 2026-12-11 01:30
    private static final Instant NOW = Instant.parse("2026-12-10T16:30:00Z");

    final JobOperator jobOperator = mock(JobOperator.class);
    final Job job = mock(Job.class);
    final InterbankAlerts alerts = mock(InterbankAlerts.class);
    final SettlementReconciliation reconciliation = new SettlementReconciliation(
            jobOperator,
            job,
            alerts,
            mock(JdbcClient.class),
            Clock.fixed(NOW, ZoneOffset.UTC),
            new SettlementReconciliationProperties(Path.of("unused"), 3, DataSize.ofMegabytes(1)));

    @Test
    void 한국_날짜로_어제부터_거슬러_오래된_정산일부터_돌린다() throws Exception {
        when(jobOperator.start(eq(job), any())).thenThrow(new JobInstanceAlreadyCompleteException("done"));

        reconciliation.run();

        ArgumentCaptor<JobParameters> parameters = ArgumentCaptor.forClass(JobParameters.class);
        verify(jobOperator, times(3)).start(eq(job), parameters.capture());
        assertThat(parameters.getAllValues())
                .extracting(p -> p.getLocalDate(SettlementReconciliationJobConfig.DATE_PARAMETER))
                .containsExactly(
                        LocalDate.parse("2026-12-08"), LocalDate.parse("2026-12-09"), LocalDate.parse("2026-12-10"));
    }

    @Test
    void 한_정산일에서_예상_못_한_오류가_나도_알리고_나머지_정산일을_돈다() throws Exception {
        when(jobOperator.start(eq(job), any()))
                .thenThrow(new IllegalStateException("job repository unavailable"))
                .thenThrow(new JobInstanceAlreadyCompleteException("done"));

        reconciliation.run();

        verify(jobOperator, times(3)).start(eq(job), any());
        verify(alerts).reportSettlementFailed();
    }

    @Test
    void 실행_중으로_남은_정산일은_알린다() throws Exception {
        when(jobOperator.start(eq(job), any())).thenThrow(new JobExecutionAlreadyRunningException("running"));

        assertThat(reconciliation.reconcile(LocalDate.parse("2026-12-10"))).isEqualTo(BatchStatus.STARTED);

        verify(alerts).reportSettlementFailed();
    }
}

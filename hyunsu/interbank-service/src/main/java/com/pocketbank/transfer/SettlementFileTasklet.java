package com.pocketbank.transfer;

import com.pocketbank.external.ExternalBankApi;
import com.pocketbank.external.SettlementRecordsLostException;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.configuration.annotation.StepScope;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.scope.context.ChunkContext;
import org.springframework.batch.core.step.StepContribution;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.batch.core.step.tasklet.Tasklet;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

// 정산 파일을 받아 규격대로인지 검사하고, 처음 받은 파일과 같은지 해시로 확인한 뒤 싣기 단계가 읽을 이름으로 옮긴다
@Component
@StepScope
class SettlementFileTasklet implements Tasklet {

    private static final Logger log = LoggerFactory.getLogger(SettlementFileTasklet.class);

    private final ExternalBankApi externalBankApi;
    private final JobRepository jobRepository;
    private final SettlementReconciliationProperties properties;
    private final JdbcClient jdbcClient;
    private final TransactionTemplate transactionTemplate;
    private final InterbankAlerts alerts;
    private final Clock clock;
    private final LocalDate date;

    SettlementFileTasklet(
            ExternalBankApi externalBankApi,
            JobRepository jobRepository,
            SettlementReconciliationProperties properties,
            JdbcClient jdbcClient,
            TransactionTemplate transactionTemplate,
            InterbankAlerts alerts,
            Clock clock,
            @Value("#{jobParameters['" + SettlementReconciliationJobConfig.DATE_PARAMETER + "']}") LocalDate date) {
        this.externalBankApi = externalBankApi;
        this.jobRepository = jobRepository;
        this.properties = properties;
        this.jdbcClient = jdbcClient;
        this.transactionTemplate = transactionTemplate;
        this.alerts = alerts;
        this.clock = clock;
        this.date = date;
    }

    @Override
    public RepeatStatus execute(StepContribution contribution, ChunkContext chunkContext) throws IOException {
        if (loadCompleted(chunkContext)) {
            log.info("settlement lines already loaded, not downloading again date={}", date);
            return RepeatStatus.FINISHED;
        }
        Path workDir = properties.workDir();
        Files.createDirectories(workDir);
        Path part = SettlementFile.partPath(workDir, date);
        try (OutputStream out = Files.newOutputStream(part)) {
            externalBankApi.downloadSettlementFile(
                    date, properties.maxFileSize().toBytes(), out);
        } catch (SettlementRecordsLostException e) {
            // 함정: 다시 받아도 그날 기록은 돌아오지 않는다. 실패로 끝내면 매시 다시 받고 며칠 동안 실패 알림이 반복된다
            log.error("settlement records lost by the bank date={}", date);
            contribution.setExitStatus(SettlementReconciliationJobConfig.RECORDS_LOST);
            return RepeatStatus.FINISHED;
        }
        SettlementFile.Summary summary = SettlementFile.verify(part, date);
        requireSameAsFirst(summary);
        Files.move(part, SettlementFile.path(workDir, date), StandardCopyOption.ATOMIC_MOVE);
        return RepeatStatus.FINISHED;
    }

    // 함정: 싣기 단계가 끝난 날도 다시 받으면, 그 사이 상대가 기록을 잃거나(410) 파일을 고쳤을 때 비교만 남은 그날이 막힌다
    // 끝난 싣기 단계는 Batch 가 다시 돌리지 않아 파일이 필요 없다. 줄 수로 판단하면 싣기가 끝나기 전에 멈춘 날 파일 없이 이어 읽다 막힌다
    private boolean loadCompleted(ChunkContext chunkContext) {
        StepExecution load = jobRepository.getLastStepExecution(
                chunkContext
                        .getStepContext()
                        .getStepExecution()
                        .getJobExecution()
                        .getJobInstance(),
                SettlementReconciliationJobConfig.LOAD_STEP);
        return load != null && load.getStatus() == BatchStatus.COMPLETED;
    }

    // 정산일마다 처음 검사를 통과한 파일의 해시를 남기고 덮어쓰지 않는다
    // 함정: 싣기는 실행 기록의 줄 위치부터 잇는다. 다시 받은 파일이 다르면 앞 파일의 줄과 섞인다
    private void requireSameAsFirst(SettlementFile.Summary summary) {
        String sha256 = summary.sha256();
        String first = transactionTemplate.execute(tx -> {
            jdbcClient
                    .sql("INSERT INTO settlement_files (settlement_date, sha256, line_count, total, verified_at)"
                            + " VALUES (:date, :sha256, :count, :total, :now) ON CONFLICT (settlement_date) DO NOTHING")
                    .param("date", date)
                    .param("sha256", sha256)
                    .param("count", summary.count())
                    .param("total", summary.total())
                    .param("now", OffsetDateTime.now(clock).truncatedTo(ChronoUnit.MICROS))
                    .update();
            return jdbcClient
                    .sql("SELECT sha256 FROM settlement_files WHERE settlement_date = ?")
                    .param(date)
                    .query(String.class)
                    .single();
        });
        if (!sha256.equals(first)) {
            log.error("settlement file changed date={} first={} now={}", date, first, sha256);
            alerts.reportSettlementFileChanged();
            throw new IllegalStateException("settlement file changed date=" + date);
        }
    }
}

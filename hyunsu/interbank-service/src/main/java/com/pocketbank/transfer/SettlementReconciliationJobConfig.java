package com.pocketbank.transfer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.ExitStatus;
import org.springframework.batch.core.configuration.annotation.StepScope;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.listener.JobExecutionListener;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.Step;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.infrastructure.item.ItemProcessor;
import org.springframework.batch.infrastructure.item.database.JdbcBatchItemWriter;
import org.springframework.batch.infrastructure.item.database.builder.JdbcBatchItemWriterBuilder;
import org.springframework.batch.infrastructure.item.file.FlatFileItemReader;
import org.springframework.batch.infrastructure.item.file.builder.FlatFileItemReaderBuilder;
import org.springframework.batch.infrastructure.item.file.mapping.PassThroughLineMapper;
import org.springframework.batch.infrastructure.support.transaction.ResourcelessTransactionManager;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.FileSystemResource;
import org.springframework.transaction.PlatformTransactionManager;

// 정산 파일 대사 작업: 파일 받기·검사 → 줄 싣기(청크) → 우리 송금 건과 비교. 작업 인스턴스는 정산일마다 하나다
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(SettlementReconciliationProperties.class)
class SettlementReconciliationJobConfig {

    static final String JOB_NAME = "settlementReconciliation";
    static final String DATE_PARAMETER = "settlementDate";
    static final String LOAD_STEP = "loadSettlementLines";
    // 상대 은행이 그날 기록을 잃었다. 싣기·비교 없이 작업을 COMPLETED 로 끝내 그 정산일을 다시 돌리지 않고, 작업 종료 코드로 남긴다
    static final ExitStatus RECORDS_LOST = new ExitStatus("RECORDS_LOST");
    private static final int CHUNK_SIZE = 500;

    private static final Logger log = LoggerFactory.getLogger(SettlementReconciliationJobConfig.class);

    @Bean
    Job settlementReconciliationJob(
            JobRepository jobRepository,
            Step fetchSettlementFile,
            Step loadSettlementLines,
            Step compareSettlement,
            SettlementReconciliationProperties properties) {
        return new JobBuilder(JOB_NAME, jobRepository)
                .start(fetchSettlementFile)
                .on(RECORDS_LOST.getExitCode())
                .end(RECORDS_LOST.getExitCode())
                // 함정: "*" 로 두면 받기가 실패(FAILED)해도 싣기로 넘어간다
                .from(fetchSettlementFile)
                .on(ExitStatus.COMPLETED.getExitCode())
                .to(loadSettlementLines)
                .next(compareSettlement)
                .end()
                .listener(deleteFilesAfterJob(properties))
                .build();
    }

    // 성공·실패 모두 작업 폴더를 비운다. 강제 종료로 남은 파일(받다 만 .part 포함)도 다음 작업이 끝날 때 지워진다
    // 대사 작업은 예약 작업 잠금으로 한 번에 하나만 돌아 다른 작업이 쓰는 파일이 아니다
    private static JobExecutionListener deleteFilesAfterJob(SettlementReconciliationProperties properties) {
        return new JobExecutionListener() {
            @Override
            public void afterJob(JobExecution jobExecution) {
                try {
                    SettlementFile.deleteAll(properties.workDir());
                } catch (IOException e) {
                    log.warn("settlement files not deleted workDir={}", properties.workDir(), e);
                }
            }
        };
    }

    // 함정: 상대 은행 호출을 DB 트랜잭션 안에서 하지 않는다(Resourceless). 응답을 기다리는 동안 커넥션을 쥔다
    // 함정: 다시 돌 때 이 단계도 다시 한다. 받은 파일은 재시작·다른 인스턴스에서는 없다
    @Bean
    Step fetchSettlementFile(JobRepository jobRepository, SettlementFileTasklet tasklet) {
        return new StepBuilder("fetchSettlementFile", jobRepository)
                .tasklet(tasklet, new ResourcelessTransactionManager())
                .allowStartIfComplete(true)
                .build();
    }

    // 청크마다 커밋하고 읽은 줄 수를 실행 기록에 남긴다. 중간에 실패하면 다음 실행이 그 줄부터 잇는다
    @Bean
    Step loadSettlementLines(
            JobRepository jobRepository,
            PlatformTransactionManager transactionManager,
            FlatFileItemReader<String> settlementFileReader,
            ItemProcessor<String, SettlementLine> settlementLineProcessor,
            JdbcBatchItemWriter<SettlementLine> settlementLineWriter) {
        return new StepBuilder(LOAD_STEP, jobRepository)
                .<String, SettlementLine>chunk(CHUNK_SIZE)
                .transactionManager(transactionManager)
                .reader(settlementFileReader)
                .processor(settlementLineProcessor)
                .writer(settlementLineWriter)
                .build();
    }

    @Bean
    Step compareSettlement(
            JobRepository jobRepository,
            PlatformTransactionManager transactionManager,
            SettlementCompareTasklet tasklet) {
        return new StepBuilder("compareSettlement", jobRepository)
                .tasklet(tasklet, transactionManager)
                .build();
    }

    @Bean
    @StepScope
    FlatFileItemReader<String> settlementFileReader(
            @Value("#{jobParameters['" + DATE_PARAMETER + "']}") LocalDate date,
            SettlementReconciliationProperties properties) {
        return new FlatFileItemReaderBuilder<String>()
                .name("settlementFileReader")
                .resource(new FileSystemResource(SettlementFile.path(properties.workDir(), date)))
                .encoding(StandardCharsets.UTF_8.name())
                .lineMapper(new PassThroughLineMapper())
                .build();
    }

    @Bean
    @StepScope
    ItemProcessor<String, SettlementLine> settlementLineProcessor(
            @Value("#{jobParameters['" + DATE_PARAMETER + "']}") LocalDate date) {
        return line -> SettlementFile.dataLine(line, date);
    }

    @Bean
    JdbcBatchItemWriter<SettlementLine> settlementLineWriter(DataSource dataSource) {
        return new JdbcBatchItemWriterBuilder<SettlementLine>()
                .dataSource(dataSource)
                .sql("INSERT INTO settlement_lines (settlement_date, request_id, amount) VALUES (?, ?, ?)")
                .itemPreparedStatementSetter((line, statement) -> {
                    statement.setObject(1, line.settlementDate());
                    statement.setObject(2, line.requestId());
                    statement.setBigDecimal(3, line.amount());
                })
                .build();
    }
}

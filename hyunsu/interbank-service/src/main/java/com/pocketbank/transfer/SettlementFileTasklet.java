package com.pocketbank.transfer;

import com.pocketbank.external.ExternalBankApi;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.configuration.annotation.StepScope;
import org.springframework.batch.core.scope.context.ChunkContext;
import org.springframework.batch.core.step.StepContribution;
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
    private final SettlementReconciliationProperties properties;
    private final JdbcClient jdbcClient;
    private final TransactionTemplate transactionTemplate;
    private final InterbankAlerts alerts;
    private final Clock clock;
    private final LocalDate date;

    SettlementFileTasklet(
            ExternalBankApi externalBankApi,
            SettlementReconciliationProperties properties,
            JdbcClient jdbcClient,
            TransactionTemplate transactionTemplate,
            InterbankAlerts alerts,
            Clock clock,
            @Value("#{jobParameters['" + SettlementReconciliationJobConfig.DATE_PARAMETER + "']}") LocalDate date) {
        this.externalBankApi = externalBankApi;
        this.properties = properties;
        this.jdbcClient = jdbcClient;
        this.transactionTemplate = transactionTemplate;
        this.alerts = alerts;
        this.clock = clock;
        this.date = date;
    }

    @Override
    public RepeatStatus execute(StepContribution contribution, ChunkContext chunkContext)
            throws IOException, NoSuchAlgorithmException {
        Path workDir = properties.workDir();
        Files.createDirectories(workDir);
        Path part = SettlementFile.partPath(workDir, date);
        MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
        try (OutputStream out = new DigestOutputStream(Files.newOutputStream(part), sha256)) {
            externalBankApi.downloadSettlementFile(
                    date, properties.maxFileSize().toBytes(), out);
        }
        SettlementFile.Summary summary = SettlementFile.verify(part, date);
        requireSameAsFirst(HexFormat.of().formatHex(sha256.digest()), summary);
        Files.move(part, SettlementFile.path(workDir, date), StandardCopyOption.ATOMIC_MOVE);
        return RepeatStatus.FINISHED;
    }

    // 정산일마다 처음 검사를 통과한 파일의 해시를 남기고 덮어쓰지 않는다
    // 함정: 싣기는 실행 기록의 줄 위치부터 잇는다. 다시 받은 파일이 다르면 앞 파일의 줄과 섞인다
    private void requireSameAsFirst(String sha256, SettlementFile.Summary summary) {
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

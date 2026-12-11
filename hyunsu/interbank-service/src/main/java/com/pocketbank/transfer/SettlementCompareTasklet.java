package com.pocketbank.transfer;

import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import org.springframework.batch.core.configuration.annotation.StepScope;
import org.springframework.batch.core.scope.context.ChunkContext;
import org.springframework.batch.core.step.StepContribution;
import org.springframework.batch.core.step.tasklet.Tasklet;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

// 그날 정산 줄과 그날 우리 송금 건을 맞대어 다른 것을 settlement_mismatches 에 쌓는다. 알림은 작업이 끝난 뒤 보낸다
// 대사 표는 엔티티가 없고 양쪽 전체 비교(FULL OUTER JOIN)라 순수 SQL(JdbcClient)로 쓴다
@Component
@StepScope
class SettlementCompareTasklet implements Tasklet {

    // 함정: 다시 돌아도 같은 결과여야 한다(ON CONFLICT). 이 INSERT 와 단계 완료 기록은 다른 트랜잭션이라 그 사이에 멈추면 이 단계가 다시 돈다
    private static final String INSERT_MISMATCHES = """
            WITH ours AS (
                SELECT public_id, status, amount
                FROM interbank_transfers
                WHERE requested_at >= :dayStart AND requested_at < :dayEnd
            ), lines AS (
                SELECT request_id, amount FROM settlement_lines WHERE settlement_date = :date
            )
            INSERT INTO settlement_mismatches
                (settlement_date, request_id, kind, our_status, our_amount, bank_amount, detected_at)
            SELECT :date,
                   COALESCE(o.public_id, l.request_id),
                   CASE WHEN l.request_id IS NULL THEN 'MISSING_IN_BANK'
                        WHEN o.public_id IS NULL THEN 'NOT_IN_OURS'
                        WHEN o.status <> 'SUCCEEDED' THEN 'NOT_SUCCEEDED_IN_OURS'
                        ELSE 'AMOUNT_DIFFERS' END,
                   o.status, o.amount, l.amount, :now
            FROM ours o FULL OUTER JOIN lines l ON l.request_id = o.public_id
            WHERE (l.request_id IS NULL AND o.status = 'SUCCEEDED')
               OR o.public_id IS NULL
               OR (l.request_id IS NOT NULL AND o.status <> 'SUCCEEDED')
               OR o.amount <> l.amount
            ON CONFLICT (settlement_date, request_id) DO NOTHING
            """;

    private final JdbcClient jdbcClient;
    private final Clock clock;
    private final LocalDate date;

    SettlementCompareTasklet(
            JdbcClient jdbcClient,
            Clock clock,
            @Value("#{jobParameters['" + SettlementReconciliationJobConfig.DATE_PARAMETER + "']}") LocalDate date) {
        this.jdbcClient = jdbcClient;
        this.clock = clock;
        this.date = date;
    }

    @Override
    public RepeatStatus execute(StepContribution contribution, ChunkContext chunkContext) {
        jdbcClient
                .sql(INSERT_MISMATCHES)
                .param("date", date)
                .param("dayStart", dayStart(date))
                .param("dayEnd", dayStart(date.plusDays(1)))
                .param("now", OffsetDateTime.now(clock).truncatedTo(ChronoUnit.MICROS))
                .update();
        return RepeatStatus.FINISHED;
    }

    private static OffsetDateTime dayStart(LocalDate date) {
        return date.atStartOfDay(SettlementFile.SETTLEMENT_ZONE)
                .toOffsetDateTime()
                .withOffsetSameInstant(ZoneOffset.UTC);
    }
}

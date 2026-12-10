package com.pocketbank.account.domain;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

// 누락 대사가 어디까지 확인했는지. JdbcClient 인 이유: 엔티티가 없는 한 행짜리 표다
// 함정: 커넥션 자동 커밋이 꺼져 있어 트랜잭션 없이 UPDATE 하면 반납 때 롤백된다
@Component
class TransactionEventCursor {

    private final JdbcClient jdbcClient;

    TransactionEventCursor(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    @Transactional(readOnly = true)
    Instant checkedUntil() {
        return jdbcClient
                .sql("SELECT checked_until FROM transaction_event_reconciliation WHERE id = 1")
                .query(OffsetDateTime.class)
                .single()
                .toInstant();
    }

    // 앞으로만 간다
    @Transactional
    void advanceTo(Instant checkedUntil) {
        jdbcClient
                .sql("UPDATE transaction_event_reconciliation SET checked_until = :to"
                        + " WHERE id = 1 AND checked_until < :to")
                .param("to", OffsetDateTime.ofInstant(checkedUntil, ZoneOffset.UTC))
                .update();
    }
}

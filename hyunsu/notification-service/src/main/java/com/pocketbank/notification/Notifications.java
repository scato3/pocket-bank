package com.pocketbank.notification;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

// 받은 거래와 계좌별 알림. JdbcClient 인 이유: 받은 기록 선점이 INSERT … ON CONFLICT DO NOTHING 이라 JPA 로 못 쓴다
@Component
public class Notifications {

    private final JdbcClient jdbcClient;

    Notifications(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    // 처음 받은 거래면 받은 기록과 알림을 남기고 true. 이미 받았으면 아무것도 하지 않고 false
    // 함정: 받은 기록과 알림을 한 트랜잭션에 넣는다. 따로 커밋하면 알림 없이 "받음"만 남아 누락 대사도 다시 보내지 않는다
    @Transactional
    boolean record(TransactionPosted posted, Instant now) {
        int inserted = jdbcClient
                .sql("INSERT INTO received_transactions (transaction_id, transaction_type, posted_at, received_at)"
                        + " VALUES (:id, :type, :postedAt, :now) ON CONFLICT DO NOTHING")
                .param("id", posted.transactionId())
                .param("type", posted.type())
                .param("postedAt", utc(posted.postedAt()))
                .param("now", utc(now))
                .update();
        if (inserted == 0) {
            return false;
        }
        for (TransactionPosted.Movement movement : posted.movements()) {
            jdbcClient
                    .sql("INSERT INTO notifications (transaction_id, account_number, direction, amount, created_at)"
                            + " VALUES (:id, :account, :direction, :amount, :now)")
                    .param("id", posted.transactionId())
                    .param("account", movement.accountNumber())
                    .param("direction", movement.direction())
                    .param("amount", movement.amount())
                    .param("now", utc(now))
                    .update();
        }
        return true;
    }

    // 계정계 누락 대사가 묻는다(api)
    @Transactional(readOnly = true)
    public Set<UUID> received(Collection<UUID> transactionIds) {
        if (transactionIds.isEmpty()) {
            return Set.of();
        }
        List<UUID> found = jdbcClient
                .sql("SELECT transaction_id FROM received_transactions WHERE transaction_id IN (:ids)")
                .param("ids", transactionIds)
                .query(UUID.class)
                .list();
        return found.stream().collect(Collectors.toSet());
    }

    private static OffsetDateTime utc(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}

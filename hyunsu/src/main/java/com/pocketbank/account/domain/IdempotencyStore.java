package com.pocketbank.account.domain;

import com.pocketbank.account.AccountResult;
import com.pocketbank.account.AccountStatus;
import com.pocketbank.account.TransactionResult;
import com.pocketbank.shared.BusinessException;
import com.pocketbank.shared.ErrorCode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

// 멱등 기록(V13, 결과 컬럼 V14). 금융 거래가 두 번 실행되지 않게 막는다. 돈을 움직이는 서비스가 같은 트랜잭션 안에서 맨 먼저 claim, 처리 뒤 complete 를 부른다
// JdbcClient 순수 SQL 인 이유: 선점에 쓰는 PostgreSQL INSERT … ON CONFLICT DO NOTHING 은 JPQL 로 쓸 수 없고,
// 행 하나를 넣고 채우는 일이라 엔티티를 둘 이득이 없다. JPA 트랜잭션에 함께 묶인다(JpaTransactionManager 가 커넥션을 공유한다)
@Component
class IdempotencyStore {

    private static final HexFormat HEX = HexFormat.of();

    // 요청 해시에만 쓴다. 웹 JSON 설정과 떼어 놓아 그 설정이 바뀌어도 해시가 그대로다
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final JdbcClient jdbcClient;
    private final Clock clock;

    IdempotencyStore(JdbcClient jdbcClient, Clock clock) {
        this.jdbcClient = jdbcClient;
        this.clock = clock;
    }

    // 처음 보는 키면 선점하고 빈 값을 돌려준다(처리하라). 이미 처리된 키면 저장된 결과를 돌려준다(처리하지 말고 그대로 돌려줘라)
    // 같은 키를 다른 트랜잭션이 선점 중이면 PostgreSQL 이 INSERT 를 그 트랜잭션이 끝날 때까지 기다리게 한다(lock_timeout 3초 적용).
    // 그쪽이 커밋했으면 충돌로 0행, 롤백했으면(업무 오류) 이쪽이 선점한다(확인: IdempotencyStoreConcurrencyTest)
    // request: 요청 내용(계좌번호·금액 등)을 담은 작업별 record. 같은 키에 내용이 다르면 거부한다
    Optional<TransactionResult> claim(Scope scope, String key, Record request) {
        String requestHash = hash(request);
        int inserted = jdbcClient
                .sql("INSERT INTO idempotency_records (scope, idempotency_key, request_hash, created_at)"
                        + " VALUES (:scope, :key, :hash, :createdAt) ON CONFLICT DO NOTHING")
                .param("scope", scope.name())
                .param("key", key)
                .param("hash", requestHash)
                .param("createdAt", Timestamp.from(Instant.now(clock)))
                .update();
        if (inserted == 1) {
            return Optional.empty();
        }
        // READ COMMITTED 라 이 문장은 방금 기다린 트랜잭션이 커밋한 행을 본다
        Stored stored = jdbcClient
                .sql("SELECT request_hash, transaction_id, original_transaction_id, posted_at,"
                        + " account_number, owner_name, balance_after, account_status, account_opened_at"
                        + " FROM idempotency_records WHERE scope = :scope AND idempotency_key = :key")
                .param("scope", scope.name())
                .param("key", key)
                .query((rs, row) -> new Stored(
                        rs.getString("request_hash"),
                        rs.getObject("transaction_id", UUID.class) == null ? null : snapshot(rs)))
                .single();
        if (!stored.requestHash().equals(requestHash)) {
            throw new BusinessException(ErrorCode.IDEMPOTENCY_KEY_REUSED);
        }
        if (stored.snapshot() == null) {
            throw new IllegalStateException("idempotency record committed without result: " + scope);
        }
        return Optional.of(stored.snapshot());
    }

    // 처음 처리한 결과를 정형 컬럼에 스냅샷으로 남긴다. 상태별 필수값(취소면 원거래 번호)은 DB 가 지킨다(V15)
    // 비어 있는 행만 채운다. 컬럼 UPDATE 권한은 덮어쓰기도 허용해서 이 조건이 이미 채운 결과를 지킨다
    void complete(Scope scope, String key, TransactionResult result) {
        AccountResult account = result.account();
        int updated = jdbcClient
                .sql("UPDATE idempotency_records SET transaction_id = :transactionId,"
                        + " original_transaction_id = :originalTransactionId, posted_at = :postedAt,"
                        + " account_number = :accountNumber, owner_name = :ownerName, balance_after = :balanceAfter,"
                        + " account_status = :accountStatus, account_opened_at = :accountOpenedAt"
                        + " WHERE scope = :scope AND idempotency_key = :key AND transaction_id IS NULL")
                .param("transactionId", result.transactionId())
                .param("originalTransactionId", result.originalTransactionId())
                .param("postedAt", Timestamp.from(result.postedAt()))
                .param("accountNumber", account.accountNumber())
                .param("ownerName", account.ownerName())
                .param("balanceAfter", account.balance())
                .param("accountStatus", account.status().name())
                .param("accountOpenedAt", Timestamp.from(account.openedAt()))
                .param("scope", scope.name())
                .param("key", key)
                .update();
        if (updated != 1) {
            throw new IllegalStateException("idempotency record not claimed or already completed: " + scope);
        }
    }

    // record 를 JSON 으로 만들어 해시한다. 문자열을 구분자로 이어 붙이면 값 안의 구분자 때문에 다른 요청이 같은 문자열이 될 수 있다
    // record 필드는 선언 순서로 나가 같은 내용이면 같은 JSON 이다. 형식을 바꾸면 접두사(v1)를 올려 예전 기록과 섞이지 않게 한다
    // 함정: 금액은 호출하는 쪽이 정규화해 넣는다(1000 과 1000.00 은 같은 요청인데 BigDecimal 그대로면 JSON 이 다르다)
    static String hash(Record request) {
        try {
            String canonical = "v1:" + JSON.writeValueAsString(request);
            return HEX.formatHex(
                    MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by the Java platform", e);
        }
    }

    private static TransactionResult snapshot(ResultSet rs) throws SQLException {
        AccountResult account = new AccountResult(
                rs.getString("account_number"),
                rs.getString("owner_name"),
                rs.getBigDecimal("balance_after"),
                AccountStatus.valueOf(rs.getString("account_status")),
                rs.getObject("account_opened_at", OffsetDateTime.class).toInstant());
        return new TransactionResult(
                rs.getObject("transaction_id", UUID.class),
                rs.getObject("original_transaction_id", UUID.class),
                rs.getObject("posted_at", OffsetDateTime.class).toInstant(),
                account);
    }

    // snapshot: 저장된 결과. 선점만 하고 결과가 없으면 null
    private record Stored(String requestHash, TransactionResult snapshot) {}

    // 키의 범위(V13 ck_idempotency_records_scope 와 같은 값). HTTP 의 "메서드 + 경로 템플릿"에 해당한다
    enum Scope {
        DEPOSIT,
        WITHDRAWAL,
        TRANSFER,
        CANCEL
    }
}

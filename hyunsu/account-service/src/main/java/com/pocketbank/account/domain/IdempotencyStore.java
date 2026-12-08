package com.pocketbank.account.domain;

import com.pocketbank.account.AccountResult;
import com.pocketbank.account.AccountStatus;
import com.pocketbank.account.TransactionResult;
import com.pocketbank.shared.BusinessException;
import com.pocketbank.shared.ErrorCode;
import java.math.BigDecimal;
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

// 멱등 기록. 쓰기 요청(돈 거래·계좌 개설)이 두 번 실행되지 않게 막는다. 같은 트랜잭션 안에서 맨 먼저 claim, 처리 뒤 complete 를 부른다
// JdbcClient 인 이유: 선점의 INSERT … ON CONFLICT DO NOTHING 은 JPQL 로 못 쓴다. JPA 트랜잭션과 커넥션을 공유한다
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

    // 처음 보는 키면 선점하고 빈 값을, 이미 처리된 키면 저장된 결과를 돌려준다. 같은 키에 request 가 다르면 거부한다
    // 다른 트랜잭션이 선점 중이면 INSERT 가 그쪽이 끝날 때까지 기다린다(lock_timeout). 그쪽이 롤백하면 이쪽이 선점한다
    Optional<TransactionResult> claim(Scope scope, String key, Record request) {
        return claimStored(scope, key, request)
                .map(stored -> new TransactionResult(
                        stored.transactionId(),
                        stored.originalTransactionId(),
                        stored.postedAt().toInstant(),
                        stored.account()));
    }

    // 계좌 개설. 결과에 전표가 없어 계좌만 남긴다
    Optional<AccountResult> claimOpen(String key, Record request) {
        return claimStored(Scope.OPEN, key, request).map(Stored::account);
    }

    private Optional<Stored> claimStored(Scope scope, String key, Record request) {
        String requestHash = hash(request);
        if (insertClaim(scope, key, requestHash)) {
            return Optional.empty();
        }
        // READ COMMITTED 라 이 문장은 방금 기다린 트랜잭션이 커밋한 행을 본다
        Stored stored = jdbcClient
                .sql("SELECT request_hash, transaction_id, original_transaction_id, posted_at,"
                        + " account_number, owner_name, balance_after, account_status, account_opened_at"
                        + " FROM idempotency_records WHERE scope = :scope AND idempotency_key = :key")
                .param("scope", scope.name())
                .param("key", key)
                .query((rs, row) -> stored(rs))
                .single();
        requireSameRequest(stored.requestHash(), requestHash);
        return Optional.of(stored);
    }

    private boolean insertClaim(Scope scope, String key, String requestHash) {
        int inserted = jdbcClient
                .sql("INSERT INTO idempotency_records (scope, idempotency_key, request_hash, created_at)"
                        + " VALUES (:scope, :key, :hash, :createdAt) ON CONFLICT DO NOTHING")
                .param("scope", scope.name())
                .param("key", key)
                .param("hash", requestHash)
                .param("createdAt", Timestamp.from(Instant.now(clock)))
                .update();
        return inserted == 1;
    }

    private static void requireSameRequest(String storedHash, String requestHash) {
        if (!storedHash.equals(requestHash)) {
            throw new BusinessException(ErrorCode.IDEMPOTENCY_KEY_REUSED);
        }
    }

    // 처음 처리한 결과를 스냅샷으로 남긴다. 비어 있는 행만 채운다: UPDATE 권한은 덮어쓰기도 허용해 이 조건이 결과를 지킨다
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

    void completeOpen(String key, AccountResult account) {
        int updated = jdbcClient
                .sql("UPDATE idempotency_records SET account_number = :accountNumber, owner_name = :ownerName,"
                        + " balance_after = :balanceAfter, account_status = :accountStatus,"
                        + " account_opened_at = :accountOpenedAt"
                        + " WHERE scope = 'OPEN' AND idempotency_key = :key AND account_number IS NULL")
                .param("accountNumber", account.accountNumber())
                .param("ownerName", account.ownerName())
                .param("balanceAfter", account.balance())
                .param("accountStatus", account.status().name())
                .param("accountOpenedAt", Timestamp.from(account.openedAt()))
                .param("key", key)
                .update();
        if (updated != 1) {
            throw new IllegalStateException("idempotency record not claimed or already completed: OPEN");
        }
    }

    // 요청 해시용 금액 표기. 1000 과 1000.00 은 같은 문자열(1E+3)이 된다
    // 함정: toPlainString 금지. 해시는 금액 검증보다 먼저라 1E+100000000 이 1억 자 문자열이 돼 OOM 이 난다
    static String normalizeAmount(BigDecimal amount) {
        return amount == null ? null : amount.stripTrailingZeros().toString();
    }

    // record 를 JSON 으로 만들어 해시한다. 구분자로 이어 붙이면 값 안의 구분자 때문에 다른 요청이 같은 문자열이 된다
    // 형식을 바꾸면 접두사(v1)를 올린다. 함정: 금액은 호출하는 쪽이 정규화해 넣는다(1000 과 1000.00 은 JSON 이 다르다)
    static String hash(Record request) {
        try {
            String canonical = "v1:" + JSON.writeValueAsString(request);
            return HEX.formatHex(
                    MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by the Java platform", e);
        }
    }

    private static Stored stored(ResultSet rs) throws SQLException {
        AccountResult account = new AccountResult(
                rs.getString("account_number"),
                rs.getString("owner_name"),
                rs.getBigDecimal("balance_after"),
                AccountStatus.valueOf(rs.getString("account_status")),
                rs.getObject("account_opened_at", OffsetDateTime.class).toInstant());
        return new Stored(
                rs.getString("request_hash"),
                rs.getObject("transaction_id", UUID.class),
                rs.getObject("original_transaction_id", UUID.class),
                rs.getObject("posted_at", OffsetDateTime.class),
                account);
    }

    // 커밋된 기록에는 결과가 늘 있다. 선점과 complete() 가 한 트랜잭션이라 결과 없이 커밋되지 않는다
    // 개설(OPEN)은 전표가 없어 transactionId·postedAt 이 비어 있다
    private record Stored(
            String requestHash,
            UUID transactionId,
            UUID originalTransactionId,
            OffsetDateTime postedAt,
            AccountResult account) {}

    // 키의 범위. ck_idempotency_records_scope 와 같은 값이어야 한다
    enum Scope {
        OPEN,
        DEPOSIT,
        WITHDRAWAL,
        TRANSFER,
        CANCEL
    }
}

# 레슨 9 · ② 멱등 기록 부품 (IdempotencyStore)

- 범위: 키 선점(`claim`), 결과 채우기(`complete`), 같은 키 재요청에 결과 재생, 같은 키에 다른 내용이면 422. 서비스 연결은 ③, HTTP는 ④
- 상태: 커밋 전
- 파일: 운영 2개(새 `IdempotencyStore`, `ErrorCode.IDEMPOTENCY_KEY_REUSED`), 테스트 3개(새 `IdempotencyStoreTest`·`IdempotencyStoreConcurrencyTest`, `AccountDomainTestConfig`에 빈 한 줄)

---

## 쓰는 모양 (③에서 서비스가 이렇게 부른다)

```java
@Transactional
public AccountResult withdraw(String key, String accountNumber, BigDecimal amount) {
    Optional<AccountResult> replay = idempotencyStore.claim(Scope.WITHDRAWAL, key, new WithdrawalRequest(accountNumber, 정규화한 금액));
    if (replay.isPresent()) return replay.get();         // 이미 처리된 키: 처리하지 않고 그대로
    AccountResult result = …잠금·잔액·원장…;
    idempotencyStore.complete(Scope.WITHDRAWAL, key, result);
    return result;                                        // 업무 오류면 예외 → 롤백 → 선점도 사라진다
}
```

## 동작

1. **선점:** `INSERT … ON CONFLICT DO NOTHING`. 처음 보는 키면 1행이 들어가고 빈 값(처리하라)을 돌려준다.
2. **같은 키를 다른 트랜잭션이 선점 중이면:** PostgreSQL이 이 INSERT를 그 트랜잭션이 끝날 때까지 기다리게 한다.
   - 그쪽이 커밋했으면 충돌로 0행 → 이어지는 SELECT가 커밋된 결과를 읽어(READ COMMITTED는 문장마다 새 스냅샷) 돌려준다.
   - 그쪽이 롤백했으면(업무 오류) 이쪽 INSERT가 들어가 새로 처리한다.
   - 3초(`lock_timeout`)를 넘기면 락 대기 초과 → 기존 처리기가 409 `CONCURRENT_TRANSACTION`(같은 키로 다시 보내면 결과를 받는다). HTTP에서의 확인은 ③·④.
3. **같은 키에 내용이 다르면:** 저장된 요청 해시와 달라 `IDEMPOTENCY_KEY_REUSED`(422).
4. **결과 채우기:** `UPDATE … WHERE result IS NULL`로 비어 있는 행만 채우고 1행이 아니면 서버 오류. 앱 계정의 `UPDATE(result)` 권한만으로는 덮어쓰기를 못 막는다(①의 SHOULD IMPROVE).

- **JdbcClient인 이유:** `ON CONFLICT`는 JPQL로 쓸 수 없고, 행 하나를 넣고 채우는 일이라 엔티티를 둘 이득이 없다. `JpaTransactionManager`가 JDBC 커넥션을 공유해 같은 트랜잭션에 묶인다(롤백 테스트에서 선점이 함께 사라짐을 확인).
- **요청 해시:** 작업별 record를 JSON으로 만들어 `v1:` 접두사를 붙여 SHA-256. 구분자로 이어 붙이면 `"a|b"+"c"`와 `"a"+"b|c"`가 같아진다(테스트로 고정). 금액은 호출하는 쪽이 정규화한다(`1000`과 `1000.00`).
- **결과 JSON:** 컴포넌트 안의 `JsonMapper`를 쓴다. 웹 응답 JSON 설정이 바뀌어도 저장된 기록을 계속 읽게 웹 설정과 떼어 놓았다.

| 다른 방식 | 판단 |
|---|---|
| `Timestamp.from(Instant)` 대신 `OffsetDateTime.ofInstant(…, UTC)` | PgJDBC가 공식 지원하는 타입이라 JVM 시간대에 기대지 않는다. 지금은 JVM이 UTC라 같다 |
| 결과 타입을 제네릭으로 | 네 작업 모두 `AccountResult`를 돌려줘 지금은 필요 없다 |
| "기다리는 중"을 `pg_stat_activity`의 `wait_event_type = 'Lock'`으로 확인 | 지금은 500ms 뒤 `isNotDone`으로 본다. 막지 않는 구현이면 마지막 단언(같은 결과)에서도 잡힌다 |

```java
package com.pocketbank.account.domain;

import com.pocketbank.account.AccountResult;
import com.pocketbank.shared.BusinessException;
import com.pocketbank.shared.ErrorCode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

// 멱등 기록(V13). 돈을 움직이는 서비스가 같은 트랜잭션 안에서 맨 먼저 claim, 처리 뒤 complete 를 부른다(레슨 9 사용자 결정)
// JdbcClient 순수 SQL 인 이유: 선점에 쓰는 PostgreSQL INSERT … ON CONFLICT DO NOTHING 은 JPQL 로 쓸 수 없고,
// 행 하나를 넣고 채우는 일이라 엔티티를 둘 이득이 없다. JPA 트랜잭션에 함께 묶인다(JpaTransactionManager 가 커넥션을 공유한다)
@Component
class IdempotencyStore {

    private static final HexFormat HEX = HexFormat.of();

    // 결과 JSON 형식을 웹 응답 설정과 떼어 놓는다. 웹 JSON 설정이 바뀌어도 저장된 기록을 계속 읽을 수 있어야 한다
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
    Optional<AccountResult> claim(Scope scope, String key, Record request) {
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
                .sql(
                        "SELECT request_hash, result::text FROM idempotency_records WHERE scope = :scope AND idempotency_key = :key")
                .param("scope", scope.name())
                .param("key", key)
                .query((rs, row) -> new Stored(rs.getString(1), rs.getString(2)))
                .single();
        if (!stored.requestHash().equals(requestHash)) {
            throw new BusinessException(ErrorCode.IDEMPOTENCY_KEY_REUSED);
        }
        if (stored.result() == null) {
            throw new IllegalStateException("idempotency record committed without result: " + scope);
        }
        return Optional.of(JSON.readValue(stored.result(), AccountResult.class));
    }

    // 비어 있는 행만 채운다. UPDATE(result) 권한만으로는 이미 채운 결과를 덮어쓰는 걸 막지 못한다
    void complete(Scope scope, String key, AccountResult result) {
        int updated = jdbcClient
                .sql("UPDATE idempotency_records SET result = CAST(:result AS JSONB)"
                        + " WHERE scope = :scope AND idempotency_key = :key AND result IS NULL")
                .param("result", JSON.writeValueAsString(result))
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

    private record Stored(String requestHash, String result) {}

    // 키의 범위(V13 ck_idempotency_records_scope 와 같은 값). HTTP 의 "메서드 + 경로 템플릿"에 해당한다
    enum Scope {
        DEPOSIT,
        WITHDRAWAL,
        TRANSFER,
        CANCEL
    }
}
```

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java b/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
index 395d079..1b15b49 100644
--- a/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
@@ -33,6 +33,8 @@ public enum ErrorCode {
     CANCEL_PERIOD_EXPIRED(HttpStatus.UNPROCESSABLE_CONTENT, "거래한 날에만 취소할 수 있습니다"),
     // 이체 취소가 받은 계좌 때문에(잔액 부족, 정지·해지) 거부됐다. 이유를 나누지 않는다. 상대 계좌의 잔액·상태가 새어 나간다
     TRANSFER_CANCEL_REJECTED_BY_RECEIVER(HttpStatus.UNPROCESSABLE_CONTENT, "받은 계좌 사정으로 이체를 취소할 수 없습니다"),
+    // 같은 멱등키로 내용(계좌·금액 등)이 다른 요청이 왔다. 앞 결과를 돌려주면 클라이언트는 이 요청이 처리된 줄 안다
+    IDEMPOTENCY_KEY_REUSED(HttpStatus.UNPROCESSABLE_CONTENT, "같은 멱등키로 다른 요청을 보낼 수 없습니다"),
     // 같은 계좌의 다른 거래와 겹쳐 처리하지 못했다. 요청 하나가 트랜잭션 하나라 롤백이 보장돼 다시 보내도 된다
     // 여러 트랜잭션으로 나뉘는 흐름(지급 보류 → 송금 등)에서는 앞 단계가 커밋됐을 수 있어 이 코드로 재시도를 안내하지 않는다
     CONCURRENT_TRANSACTION(HttpStatus.CONFLICT, "처리 중인 다른 거래가 있습니다. 잠시 후 다시 시도해 주세요"),
```

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `IdempotencyStoreTest` (새) | 처음 키는 선점, 결과를 채운 뒤 같은 키면 그 결과 / 같은 키 다른 내용 422 / 작업이 다르면 새로 선점 / 이미 채운 결과는 다시 못 채움 / 결과 없이 커밋된 기록은 서버 오류 / 이어 붙이면 같아지는 두 요청도 해시가 다르다 / 코드의 작업은 모두 DB가 허용 |
| `IdempotencyStoreConcurrencyTest` (새, 실제 커밋) | 앞 요청이 커밋하면 기다리던 같은 키 요청은 그 결과를 받는다 / 앞 요청이 롤백하면 기다리던 요청이 새로 선점한다. 뒤 요청은 앞이 끝나기 전에 돌아오지 않는다 |
| `AccountDomainTestConfig` | `IdempotencyStore` 빈 |

## 검증

- **재현 → 수정:** 테스트를 먼저 써 컴파일 실패(`IdempotencyStore` 없음) → 구현 → 통과
- **변이:** 결과 채우기에서 `result IS NULL`을 빼면 "이미 채운 결과" 테스트 실패 → 되돌림
- **`./gradlew check --rerun-tasks`:** 종료 코드 0, 테스트 364개 통과

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음 | — |
| SHOULD IMPROVE | 동시성 테스트가 `claimed.await` 결과를 버리고, 롤백 쪽 첫 선점을 확인하지 않는다 | 둘 다 단언 |
| SHOULD IMPROVE | 해시 입력을 문자열로 이어 붙이면 구분자 충돌, 금액 scale 차이로 같은 요청이 거부될 수 있다 | 작업별 record → JSON + `v1:`, 금액 정규화는 호출 쪽(③) |
| ALTERNATIVE | 위 표 | — |
| DEFER | 3초 넘게 기다리면 409인지 HTTP로 확인(③·④) / 보관 기간 정리가 선점과 조회 사이에 행을 지우는 경우 / 결과 JSON 형식이 바뀔 때 예전 기록 읽기 테스트 | 이후 |
| KEEP | READ COMMITTED 선점의 정확성, JPA 트랜잭션 공유, 락 순서(멱등 키 → 계좌), 컴포넌트 전용 JsonMapper | — |

## 바뀐 파일

```
 M src/main/java/com/pocketbank/shared/ErrorCode.java
 M src/test/java/com/pocketbank/account/domain/AccountDomainTestConfig.java
?? src/main/java/com/pocketbank/account/domain/IdempotencyStore.java
?? src/test/java/com/pocketbank/account/domain/IdempotencyStoreConcurrencyTest.java
?? src/test/java/com/pocketbank/account/domain/IdempotencyStoreTest.java
 M ROADMAP.md
 M docs/changes/09-idempotency.md
?? docs/changes/09-idempotency-2.md
```

## 남은 작업

③ 입금·출금·이체·취소 서비스 연결(작업별 요청 record, 금액 정규화, 같은 키 재요청은 잔액·원장이 그대로) → ④ HTTP 헤더

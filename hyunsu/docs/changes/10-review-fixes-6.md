# 레슨 10 · 덜어내기 ⓐ 멱등 예전 형식 제거

- 범위: 멱등 결과를 JSON(`result`)으로 저장하던 시절의 기록을 읽던 분기와 컬럼을 지운다. 그런 기록은 운영에 없고, 로컬·테스트 DB의 멱등 기록도 0건이었다(①-c 때 확인)
- 상태: 커밋 전
- 사용자 결정: 외부 비판("존재하지 않는 상황을 방어한다")을 받아들여 덜어내기 묶음을 진행한다
- 파일:
  - 운영 4개: `V15__drop_idempotency_json_result.sql`(새 파일), `IdempotencyStore`, `TransactionResult`, `AccountController`(주석만)
  - 테스트 3개: `IdempotencyStoreTest`, `IdempotencyTableTest`, `TestAccounts`
  - 대부분 지우는 변경이다

---

## 판단

- ①-c에서 "기존 원장과 멱등 기록은 고치거나 지우지 않는다"는 원칙을 세운 건, 있지도 않은 운영 데이터를 가정한 것이었다.
  - 그 원칙 때문에 생긴 것: 예전 JSON을 읽는 분기, 필수 칸 검사, WARN 로그, 행의 세 상태 CHECK, 관련 테스트
- 이제 행은 둘 중 하나다.
  - 선점: 결과 칸이 모두 비어 있다
  - 완료: 필수값이 모두 있고, 취소면 원거래 번호도 있다
- `TransactionResult`의 `transactionId`·`postedAt`은 더 이상 비어 있을 수 없다.

## 파일별 변경

### `V15__drop_idempotency_json_result.sql` (새 파일)

```sql
-- 멱등 결과를 JSON(result)으로 저장한 기록은 운영에 없다(운영 배포 전이고, 로컬·테스트 DB 의 멱등 기록도 0건이었다)
-- 읽을 일이 없는 칸이라 지우고, 행의 상태를 선점(결과 없음)과 완료(필수값 모두 있음) 둘로 줄인다
ALTER TABLE idempotency_records
    DROP CONSTRAINT ck_idempotency_records_result_state,
    DROP COLUMN result,
    ADD CONSTRAINT ck_idempotency_records_result_state CHECK (
        (transaction_id IS NULL AND original_transaction_id IS NULL AND posted_at IS NULL
            AND account_number IS NULL AND owner_name IS NULL AND balance_after IS NULL
            AND account_status IS NULL AND account_opened_at IS NULL)
        OR
        (transaction_id IS NOT NULL AND posted_at IS NOT NULL
            AND account_number IS NOT NULL AND owner_name IS NOT NULL AND balance_after IS NOT NULL
            AND account_status IS NOT NULL AND account_opened_at IS NOT NULL
            AND (scope = 'CANCEL') = (original_transaction_id IS NOT NULL))
    );
```

- 열 단위 권한은 열에 붙어 저장돼 DROP COLUMN 때 함께 사라진다(서브 에이전트 확인).
- 운영 DB가 있었다면, 지우기 전에 `result`가 찬 행이 있는지 확인하고 있으면 멈추는 단계가 필요했다. 지금은 그런 행이 없어서 넣지 않는다.

### `IdempotencyStore`, `TransactionResult`, `AccountController`

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/TransactionResult.java b/hyunsu/src/main/java/com/pocketbank/account/TransactionResult.java
index 5c3c1da..1f32b83 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/TransactionResult.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/TransactionResult.java
@@ -7,11 +7,12 @@ import java.util.UUID;
 // 돈이 움직인 거래 하나의 결과. 계좌 상태(account)는 이 거래가 끝난 뒤의 값이다
 // transactionId: 이번 거래의 전표 번호. 취소면 새로 남긴 역분개 전표의 번호다. 같은 멱등키로 다시 오면 처음 번호 그대로다
 // originalTransactionId: 취소한 원거래 번호. 취소가 아니면 null
-// transactionId·postedAt 은 null 일 수 있다(예전 멱등 기록, IdempotencyStore)
 public record TransactionResult(
         UUID transactionId, UUID originalTransactionId, Instant postedAt, AccountResult account) {
 
     public TransactionResult {
+        Objects.requireNonNull(transactionId, "transactionId");
+        Objects.requireNonNull(postedAt, "postedAt");
         Objects.requireNonNull(account, "account");
     }
 }
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/IdempotencyStore.java b/hyunsu/src/main/java/com/pocketbank/account/domain/IdempotencyStore.java
index dac1003..4d095e4 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/IdempotencyStore.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/IdempotencyStore.java
@@ -15,14 +15,10 @@ import java.time.Clock;
 import java.time.Instant;
 import java.time.OffsetDateTime;
 import java.util.HexFormat;
-import java.util.List;
 import java.util.Optional;
 import java.util.UUID;
-import org.slf4j.Logger;
-import org.slf4j.LoggerFactory;
 import org.springframework.jdbc.core.simple.JdbcClient;
 import org.springframework.stereotype.Component;
-import tools.jackson.databind.JsonNode;
 import tools.jackson.databind.json.JsonMapper;
 
 // 멱등 기록(V13, 결과 컬럼 V14). 금융 거래가 두 번 실행되지 않게 막는다. 돈을 움직이는 서비스가 같은 트랜잭션 안에서 맨 먼저 claim, 처리 뒤 complete 를 부른다
@@ -31,15 +27,9 @@ import tools.jackson.databind.json.JsonMapper;
 @Component
 class IdempotencyStore {
 
-    private static final Logger log = LoggerFactory.getLogger(IdempotencyStore.class);
-
     private static final HexFormat HEX = HexFormat.of();
 
-    // V14 이전 결과(AccountResult JSON)의 칸. 그때 저장한 모양 그대로라 AccountResult 가 바뀌어도 고치지 않는다
-    private static final List<String> LEGACY_FIELDS =
-            List.of("accountNumber", "ownerName", "balance", "status", "openedAt");
-
-    // 요청 해시와 V14 이전 결과를 읽는 데 쓴다. 웹 JSON 설정과 떼어 놓아 그 설정이 바뀌어도 해시와 예전 기록이 그대로다
+    // 요청 해시에만 쓴다. 웹 JSON 설정과 떼어 놓아 그 설정이 바뀌어도 해시가 그대로다
     private static final JsonMapper JSON = JsonMapper.builder().build();
 
     private final JdbcClient jdbcClient;
@@ -69,29 +59,25 @@ class IdempotencyStore {
         }
         // READ COMMITTED 라 이 문장은 방금 기다린 트랜잭션이 커밋한 행을 본다
         Stored stored = jdbcClient
-                .sql("SELECT request_hash, result::text, transaction_id, original_transaction_id, posted_at,"
+                .sql("SELECT request_hash, transaction_id, original_transaction_id, posted_at,"
                         + " account_number, owner_name, balance_after, account_status, account_opened_at"
                         + " FROM idempotency_records WHERE scope = :scope AND idempotency_key = :key")
                 .param("scope", scope.name())
                 .param("key", key)
                 .query((rs, row) -> new Stored(
                         rs.getString("request_hash"),
-                        rs.getString("result"),
                         rs.getObject("transaction_id", UUID.class) == null ? null : snapshot(rs)))
                 .single();
         if (!stored.requestHash().equals(requestHash)) {
             throw new BusinessException(ErrorCode.IDEMPOTENCY_KEY_REUSED);
         }
-        if (stored.snapshot() != null) {
-            return Optional.of(stored.snapshot());
+        if (stored.snapshot() == null) {
+            throw new IllegalStateException("idempotency record committed without result: " + scope);
         }
-        if (stored.legacyResult() != null) {
-            return Optional.of(readLegacy(scope, stored.legacyResult()));
-        }
-        throw new IllegalStateException("idempotency record committed without result: " + scope);
+        return Optional.of(stored.snapshot());
     }
 
-    // 처음 처리한 결과를 정형 컬럼에 스냅샷으로 남긴다. 상태별 필수값(취소면 원거래 번호)은 DB 가 지킨다(V14)
+    // 처음 처리한 결과를 정형 컬럼에 스냅샷으로 남긴다. 상태별 필수값(취소면 원거래 번호)은 DB 가 지킨다(V15)
     // 비어 있는 행만 채운다. 컬럼 UPDATE 권한은 덮어쓰기도 허용해서 이 조건이 이미 채운 결과를 지킨다
     void complete(Scope scope, String key, TransactionResult result) {
         AccountResult account = result.account();
@@ -100,16 +86,15 @@ class IdempotencyStore {
                         + " original_transaction_id = :originalTransactionId, posted_at = :postedAt,"
                         + " account_number = :accountNumber, owner_name = :ownerName, balance_after = :balanceAfter,"
                         + " account_status = :accountStatus, account_opened_at = :accountOpenedAt"
-                        + " WHERE scope = :scope AND idempotency_key = :key"
-                        + " AND result IS NULL AND transaction_id IS NULL")
+                        + " WHERE scope = :scope AND idempotency_key = :key AND transaction_id IS NULL")
                 .param("transactionId", result.transactionId())
                 .param("originalTransactionId", result.originalTransactionId())
-                .param("postedAt", timestamp(result.postedAt()))
+                .param("postedAt", Timestamp.from(result.postedAt()))
                 .param("accountNumber", account.accountNumber())
                 .param("ownerName", account.ownerName())
                 .param("balanceAfter", account.balance())
                 .param("accountStatus", account.status().name())
-                .param("accountOpenedAt", timestamp(account.openedAt()))
+                .param("accountOpenedAt", Timestamp.from(account.openedAt()))
                 .param("scope", scope.name())
                 .param("key", key)
                 .update();
@@ -145,29 +130,8 @@ class IdempotencyStore {
                 account);
     }
 
-    // V14 이전에는 계좌 결과(AccountResult)만 JSON 으로 저장했다. 거래번호를 믿을 만하게 찾을 방법이 없어, 같은 키로 다시 온
-    // 요청이 500 이 되지 않게 계좌 결과만 돌려주고 거래번호는 비운다. 필수 칸이 하나라도 없으면 망가진 기록이라 돌려주지 않는다
-    // 이 분기와 result 컬럼은 멱등 기록 보존 기간과 만료된 키의 처리 정책이 정해진 뒤에 지운다
-    private static TransactionResult readLegacy(Scope scope, String json) {
-        JsonNode node = JSON.readTree(json);
-        for (String field : LEGACY_FIELDS) {
-            if (!node.isObject()
-                    || node.path(field).isMissingNode()
-                    || node.path(field).isNull()) {
-                throw new IllegalStateException("idempotency result missing " + field + ": " + scope);
-            }
-        }
-        log.warn("replayed idempotency result stored before transaction ids scope={}", scope);
-        // 값은 트리가 아니라 원문에서 읽는다(트리는 소수를 double 로 만든다)
-        return new TransactionResult(null, null, null, JSON.readValue(json, AccountResult.class));
-    }
-
-    private static Timestamp timestamp(Instant instant) {
-        return instant == null ? null : Timestamp.from(instant);
-    }
-
-    // snapshot: V14 컬럼의 결과(없으면 null), legacyResult: V14 이전 JSON 결과
-    private record Stored(String requestHash, String legacyResult, TransactionResult snapshot) {}
+    // snapshot: 저장된 결과. 선점만 하고 결과가 없으면 null
+    private record Stored(String requestHash, TransactionResult snapshot) {}
 
     // 키의 범위(V13 ck_idempotency_records_scope 와 같은 값). HTTP 의 "메서드 + 경로 템플릿"에 해당한다
     enum Scope {
diff --git a/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java b/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
index 3e3d11c..bae66ea 100644
--- a/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
+++ b/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
@@ -190,8 +190,7 @@ class AccountController {
     }
 
     // 돈이 움직인 거래의 응답. 이번 거래번호로 내역을 다시 조회하지 않고도 거래를 확인·취소할 수 있다
-    // originalTransactionId 는 취소일 때만 있다(취소한 원거래). 거래번호가 생기기 전에 처리된 요청을 같은 멱등키로 다시 보내면
-    // transactionId·postedAt 이 null 이다
+    // originalTransactionId 는 취소일 때만 있다(취소한 원거래)
     record TransactionResponse(
             UUID transactionId, UUID originalTransactionId, Instant postedAt, AccountResponse account) {
```

## 검토 후 유지: 멱등 테이블의 열 단위 GRANT

ROADMAP에는 "컬럼 GRANT 제거"로 적어 두었지만 남긴다.
- V14는 이미 적용됐다. 단순하게 되돌리려면 GRANT·REVOKE 문을 새로 써야 해서 오히려 코드가 늘어난다.
- UPDATE 열 제한을 풀면 앱 계정이 `request_hash`·`scope`·`idempotency_key`를 바꿀 수 있게 된다. 그러면 같은 키로 다시 온 요청이 다른 결과를 받는 위험이 다시 열린다(서브 에이전트 지적).

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `IdempotencyStoreTest` | 예전 JSON 재생과 망가진 예전 JSON 테스트, 소유자 접속 헬퍼, 정리용 `@AfterEach`를 지웠다. "결과 없이 커밋된 행"은 앱 계정으로 넣는다(롤백되는 트랜잭션). "거래번호·거래 시각 없는 결과는 DB가 거부" 테스트는 "`TransactionResult`가 거래번호·거래 시각·계좌를 반드시 요구한다"로 바꿨다 |
| `IdempotencyTableTest` | `result` 권한 테스트 두 개와 JSON·새 컬럼이 섞인 행 테스트를 지웠다. "결과 칸이 일부만 찬 행(예금주만)은 CHECK가 거부한다"를 더했다 |
| `TestAccounts` | 예전 JSON의 계좌번호로 멱등 기록을 찾던 조건을 지웠다 |

## 검증

- **재현:** 지우는 변경이라 실패를 먼저 보이는 재현은 없다. 다음 둘로 확인했다.
  - 남은 테스트가 같은 동작(스냅샷 재생, 원장과 일치, DB 거부)을 계속 확인한다.
  - 새 `TransactionResult` 필수값 테스트는 변경 전 코드에서 실패한다(null을 허용했다).
- **`./gradlew check`:** 종료 코드 0. `test` 486개 통과(예전 형식 테스트를 지워 줄었다)
- **서브 에이전트 검증:** 이번부터 "지워도 되는가, 불필요하게 더한 것은 없는가"도 함께 물었다.

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | `AccountController.TransactionResponse` 주석에 "예전 멱등 기록이면 transactionId·postedAt이 null"이 남아 있다 | 지웠다 |
| SHOULD IMPROVE | `IdempotencyStore` 주석이 CHECK를 V14로 가리킨다 | V15로 고쳤다 |
| SHOULD IMPROVE | ROADMAP의 "컬럼 GRANT 제거"와 실제가 다르다 | 위 "검토 후 유지"와 ROADMAP에 적었다 |
| ALTERNATIVE | 지우기 전에 `result`가 찬 행이 있는지 확인하는 `DO` 블록 | 없는 상황이라 넣지 않는다. 위에 적었다 |
| DEFER | 예전 문서(09·10-review-fixes)의 `result` 설명 | 그때의 이력이라 고치지 않는다 |
| KEEP | V15 한 ALTER 안의 순서, 열 단위 권한이 함께 사라지는 것, 두 상태 CHECK와 `complete()`의 `transaction_id IS NULL` 조건, 해시 전용 `JsonMapper`. 불필요하게 더한 것은 없음 | — |

## 바뀐 파일

```
 M ROADMAP.md
 M src/main/java/com/pocketbank/account/TransactionResult.java
 M src/main/java/com/pocketbank/account/domain/IdempotencyStore.java
 M src/main/java/com/pocketbank/channel/api/AccountController.java
 M src/test/java/com/pocketbank/TestAccounts.java
 M src/test/java/com/pocketbank/account/IdempotencyTableTest.java
 M src/test/java/com/pocketbank/account/domain/IdempotencyStoreTest.java
?? docs/changes/10-review-fixes-6.md
?? src/main/resources/db/migration/V15__drop_idempotency_json_result.sql
```

## 남은 작업

- ⓑ Tomcat 밸브 세 파일 제거, ⓒ `RejectReason`·`ValidationCode` 단순화, ⓓ 과한 방어 줄이기

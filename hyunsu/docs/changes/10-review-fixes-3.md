# 레슨 10 · 레슨 11 전 보완 ①-c 멱등 결과를 정형 컬럼으로

- 범위: 멱등 기록의 결과를 JSON(계정계 반환 객체 그대로) 대신 정형 컬럼에 스냅샷으로 저장한다. 계정계 결과 타입과 저장 형식의 결합을 끊는다
- 상태: 커밋 전. ①-a·①-b와 함께 작업 트리에 있다. 아래 `IdempotencyStore` diff는 커밋된 상태(①-a 이전) 기준이다
- 사용자 지적: 계정계 결과를 그대로 DB에 저장하면, 그 타입을 바꿀 때마다 저장 형식이 바뀌고 예전 형식 분기가 쌓인다. 중간에 변환 계층이 필요하다
- 사용자 결정: 정형 컬럼, 응답 스냅샷 전부((가)안). 원칙:
  - 새 Flyway 마이그레이션(V13은 고치지 않는다)
  - `transaction_id`는 원장 `public_id` FK
  - 원거래 번호·기장 시각·계좌 다섯 칸을 처음 결과의 스냅샷으로 저장하고, 잔액 컬럼 이름은 `balance_after`
  - 선점·예전 JSON·새 완료 상태를 구분하는 CHECK
  - 취소면 원거래 번호가 필수이고, 일반 거래에는 없어야 한다
  - 기존 원장과 멱등 기록은 마이그레이션하거나 지우지 않는다
  - 새 기록은 컬럼으로만 저장하고, 예전 JSON은 읽기만 한다
  - `complete()`의 덮어쓰기 방지 조건과 앱 권한을 함께 본다
  - 요청 해시·비관적 락·트랜잭션 경계·HTTP 계약은 바꾸지 않는다
  - FK는 값 일치(기장 시각 등)까지 보장하지 않으므로 테스트로 원장 값과 맞춘다
  - 예전 JSON 분기는 보존 정책이 정해진 뒤 지운다
  - 별도 Entity, 범용 Mapper, 버전 관리 프레임워크, 불필요한 추상화는 쓰지 않고 JdbcClient를 유지한다
- 파일:
  - 운영 2개: `V14__idempotency_result_columns.sql`(새 파일), `IdempotencyStore`
  - 테스트 4개: `IdempotencyStoreTest`(다시 씀), `IdempotencyStoreConcurrencyTest`, `IdempotencyTableTest`, `TestAccounts`

---

## 왜 정형 컬럼인가

- 저장 형식은 이제 마이그레이션으로만 바뀐다. `TransactionResult`·`AccountResult`를 고쳐도 저장된 기록과 어긋나지 않는다. DB 스키마와 `IdempotencyStore`의 컬럼 매핑이 변환 계층이다.
- 상태별 필수값, 취소의 원거래 번호, 원장에 있는 거래번호를 DB가 지킨다.
- 멱등 기록은 금융 거래의 중복 실행을 막는 기록이다. 앱 코드만이 아니라 DB 제약으로도 지킬 가치가 있다.
- 대가: 재요청 응답에 칸이 늘면 마이그레이션이 필요하다.

## 행의 세 상태 (`ck_idempotency_records_result_state`)

| 상태 | `result`(JSONB) | 새 컬럼 |
|---|---|---|
| 선점(처리 중, 같은 트랜잭션에서 채운다) | 없음 | 모두 없음 |
| V14 이전 기록 | 있음 | 모두 없음 |
| 새 완료 기록 | 없음 | 필수값이 모두 있음. 취소면 `original_transaction_id`가 있고, 아니면 없다 |

JSON과 새 컬럼이 섞이거나, 새 컬럼이 일부만 차 있으면 거부한다. `scope`가 NOT NULL이고 나머지는 `IS [NOT] NULL` 비교라 UNKNOWN이 나오지 않는다(서브 에이전트가 진리표로 확인).

## 권한과 덮어쓰기

- 앱 계정
  - INSERT는 선점 칸 네 개(`scope`, `idempotency_key`, `request_hash`, `created_at`)만 할 수 있다.
  - UPDATE는 새 컬럼만 할 수 있다. `result`는 INSERT·UPDATE 모두 할 수 없다.
  - V13의 INSERT는 테이블 단위라 `result`를 넣을 수 있었다(서브 에이전트 지적).
- 덮어쓰기는 권한으로 막을 수 없다. 컬럼 UPDATE 권한은 덮어쓰기도 허용하기 때문이다. 그래서 `complete()`가 `result IS NULL AND transaction_id IS NULL`인 행만 채운다. CHECK 덕분에 `transaction_id`가 비어 있으면 새 컬럼이 모두 비어 있다.
- 원장 전표는 지우지 않으므로 FK의 ON DELETE는 기본값(NO ACTION)이다. 원거래 번호에도 FK를 건다.

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/IdempotencyStore.java b/hyunsu/src/main/java/com/pocketbank/account/domain/IdempotencyStore.java
index 8b4902f..dac1003 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/IdempotencyStore.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/IdempotencyStore.java
@@ -1,29 +1,45 @@
 package com.pocketbank.account.domain;
 
 import com.pocketbank.account.AccountResult;
+import com.pocketbank.account.AccountStatus;
+import com.pocketbank.account.TransactionResult;
 import com.pocketbank.shared.BusinessException;
 import com.pocketbank.shared.ErrorCode;
 import java.nio.charset.StandardCharsets;
 import java.security.MessageDigest;
 import java.security.NoSuchAlgorithmException;
+import java.sql.ResultSet;
+import java.sql.SQLException;
 import java.sql.Timestamp;
 import java.time.Clock;
 import java.time.Instant;
+import java.time.OffsetDateTime;
 import java.util.HexFormat;
+import java.util.List;
 import java.util.Optional;
+import java.util.UUID;
+import org.slf4j.Logger;
+import org.slf4j.LoggerFactory;
 import org.springframework.jdbc.core.simple.JdbcClient;
 import org.springframework.stereotype.Component;
+import tools.jackson.databind.JsonNode;
 import tools.jackson.databind.json.JsonMapper;
 
-// 멱등 기록(V13). 돈을 움직이는 서비스가 같은 트랜잭션 안에서 맨 먼저 claim, 처리 뒤 complete 를 부른다(레슨 9 사용자 결정)
+// 멱등 기록(V13, 결과 컬럼 V14). 금융 거래가 두 번 실행되지 않게 막는다. 돈을 움직이는 서비스가 같은 트랜잭션 안에서 맨 먼저 claim, 처리 뒤 complete 를 부른다
 // JdbcClient 순수 SQL 인 이유: 선점에 쓰는 PostgreSQL INSERT … ON CONFLICT DO NOTHING 은 JPQL 로 쓸 수 없고,
 // 행 하나를 넣고 채우는 일이라 엔티티를 둘 이득이 없다. JPA 트랜잭션에 함께 묶인다(JpaTransactionManager 가 커넥션을 공유한다)
 @Component
 class IdempotencyStore {
 
+    private static final Logger log = LoggerFactory.getLogger(IdempotencyStore.class);
+
     private static final HexFormat HEX = HexFormat.of();
 
-    // 결과 JSON 형식을 웹 응답 설정과 떼어 놓는다. 웹 JSON 설정이 바뀌어도 저장된 기록을 계속 읽을 수 있어야 한다
+    // V14 이전 결과(AccountResult JSON)의 칸. 그때 저장한 모양 그대로라 AccountResult 가 바뀌어도 고치지 않는다
+    private static final List<String> LEGACY_FIELDS =
+            List.of("accountNumber", "ownerName", "balance", "status", "openedAt");
+
+    // 요청 해시와 V14 이전 결과를 읽는 데 쓴다. 웹 JSON 설정과 떼어 놓아 그 설정이 바뀌어도 해시와 예전 기록이 그대로다
     private static final JsonMapper JSON = JsonMapper.builder().build();
 
     private final JdbcClient jdbcClient;
@@ -38,7 +54,7 @@ class IdempotencyStore {
     // 같은 키를 다른 트랜잭션이 선점 중이면 PostgreSQL 이 INSERT 를 그 트랜잭션이 끝날 때까지 기다리게 한다(lock_timeout 3초 적용).
     // 그쪽이 커밋했으면 충돌로 0행, 롤백했으면(업무 오류) 이쪽이 선점한다(확인: IdempotencyStoreConcurrencyTest)
     // request: 요청 내용(계좌번호·금액 등)을 담은 작업별 record. 같은 키에 내용이 다르면 거부한다
-    Optional<AccountResult> claim(Scope scope, String key, Record request) {
+    Optional<TransactionResult> claim(Scope scope, String key, Record request) {
         String requestHash = hash(request);
         int inserted = jdbcClient
                 .sql("INSERT INTO idempotency_records (scope, idempotency_key, request_hash, created_at)"
@@ -53,27 +69,47 @@ class IdempotencyStore {
         }
         // READ COMMITTED 라 이 문장은 방금 기다린 트랜잭션이 커밋한 행을 본다
         Stored stored = jdbcClient
-                .sql(
-                        "SELECT request_hash, result::text FROM idempotency_records WHERE scope = :scope AND idempotency_key = :key")
+                .sql("SELECT request_hash, result::text, transaction_id, original_transaction_id, posted_at,"
+                        + " account_number, owner_name, balance_after, account_status, account_opened_at"
+                        + " FROM idempotency_records WHERE scope = :scope AND idempotency_key = :key")
                 .param("scope", scope.name())
                 .param("key", key)
-                .query((rs, row) -> new Stored(rs.getString(1), rs.getString(2)))
+                .query((rs, row) -> new Stored(
+                        rs.getString("request_hash"),
+                        rs.getString("result"),
+                        rs.getObject("transaction_id", UUID.class) == null ? null : snapshot(rs)))
                 .single();
         if (!stored.requestHash().equals(requestHash)) {
             throw new BusinessException(ErrorCode.IDEMPOTENCY_KEY_REUSED);
         }
-        if (stored.result() == null) {
-            throw new IllegalStateException("idempotency record committed without result: " + scope);
+        if (stored.snapshot() != null) {
+            return Optional.of(stored.snapshot());
+        }
+        if (stored.legacyResult() != null) {
+            return Optional.of(readLegacy(scope, stored.legacyResult()));
         }
-        return Optional.of(JSON.readValue(stored.result(), AccountResult.class));
+        throw new IllegalStateException("idempotency record committed without result: " + scope);
     }
 
-    // 비어 있는 행만 채운다. UPDATE(result) 권한만으로는 이미 채운 결과를 덮어쓰는 걸 막지 못한다
-    void complete(Scope scope, String key, AccountResult result) {
+    // 처음 처리한 결과를 정형 컬럼에 스냅샷으로 남긴다. 상태별 필수값(취소면 원거래 번호)은 DB 가 지킨다(V14)
+    // 비어 있는 행만 채운다. 컬럼 UPDATE 권한은 덮어쓰기도 허용해서 이 조건이 이미 채운 결과를 지킨다
+    void complete(Scope scope, String key, TransactionResult result) {
+        AccountResult account = result.account();
         int updated = jdbcClient
-                .sql("UPDATE idempotency_records SET result = CAST(:result AS JSONB)"
-                        + " WHERE scope = :scope AND idempotency_key = :key AND result IS NULL")
-                .param("result", JSON.writeValueAsString(result))
+                .sql("UPDATE idempotency_records SET transaction_id = :transactionId,"
+                        + " original_transaction_id = :originalTransactionId, posted_at = :postedAt,"
+                        + " account_number = :accountNumber, owner_name = :ownerName, balance_after = :balanceAfter,"
+                        + " account_status = :accountStatus, account_opened_at = :accountOpenedAt"
+                        + " WHERE scope = :scope AND idempotency_key = :key"
+                        + " AND result IS NULL AND transaction_id IS NULL")
+                .param("transactionId", result.transactionId())
+                .param("originalTransactionId", result.originalTransactionId())
+                .param("postedAt", timestamp(result.postedAt()))
+                .param("accountNumber", account.accountNumber())
+                .param("ownerName", account.ownerName())
+                .param("balanceAfter", account.balance())
+                .param("accountStatus", account.status().name())
+                .param("accountOpenedAt", timestamp(account.openedAt()))
                 .param("scope", scope.name())
                 .param("key", key)
                 .update();
@@ -95,7 +131,43 @@ class IdempotencyStore {
         }
     }
 
-    private record Stored(String requestHash, String result) {}
+    private static TransactionResult snapshot(ResultSet rs) throws SQLException {
+        AccountResult account = new AccountResult(
+                rs.getString("account_number"),
+                rs.getString("owner_name"),
+                rs.getBigDecimal("balance_after"),
+                AccountStatus.valueOf(rs.getString("account_status")),
+                rs.getObject("account_opened_at", OffsetDateTime.class).toInstant());
+        return new TransactionResult(
+                rs.getObject("transaction_id", UUID.class),
+                rs.getObject("original_transaction_id", UUID.class),
+                rs.getObject("posted_at", OffsetDateTime.class).toInstant(),
+                account);
+    }
+
+    // V14 이전에는 계좌 결과(AccountResult)만 JSON 으로 저장했다. 거래번호를 믿을 만하게 찾을 방법이 없어, 같은 키로 다시 온
+    // 요청이 500 이 되지 않게 계좌 결과만 돌려주고 거래번호는 비운다. 필수 칸이 하나라도 없으면 망가진 기록이라 돌려주지 않는다
+    // 이 분기와 result 컬럼은 멱등 기록 보존 기간과 만료된 키의 처리 정책이 정해진 뒤에 지운다
+    private static TransactionResult readLegacy(Scope scope, String json) {
+        JsonNode node = JSON.readTree(json);
+        for (String field : LEGACY_FIELDS) {
+            if (!node.isObject()
+                    || node.path(field).isMissingNode()
+                    || node.path(field).isNull()) {
+                throw new IllegalStateException("idempotency result missing " + field + ": " + scope);
+            }
+        }
+        log.warn("replayed idempotency result stored before transaction ids scope={}", scope);
+        // 값은 트리가 아니라 원문에서 읽는다(트리는 소수를 double 로 만든다)
+        return new TransactionResult(null, null, null, JSON.readValue(json, AccountResult.class));
+    }
+
+    private static Timestamp timestamp(Instant instant) {
+        return instant == null ? null : Timestamp.from(instant);
+    }
+
+    // snapshot: V14 컬럼의 결과(없으면 null), legacyResult: V14 이전 JSON 결과
+    private record Stored(String requestHash, String legacyResult, TransactionResult snapshot) {}
 
     // 키의 범위(V13 ck_idempotency_records_scope 와 같은 값). HTTP 의 "메서드 + 경로 템플릿"에 해당한다
     enum Scope {
diff --git a/hyunsu/src/main/resources/db/migration/V14__idempotency_result_columns.sql b/hyunsu/src/main/resources/db/migration/V14__idempotency_result_columns.sql
new file mode 100644
index 0000000..e80a7bd
--- /dev/null
+++ b/hyunsu/src/main/resources/db/migration/V14__idempotency_result_columns.sql
@@ -0,0 +1,46 @@
+-- 멱등 기록의 결과를 정형 컬럼으로 저장한다. 처음 처리했을 때 돌려준 거래 결과의 스냅샷이다
+-- 결과를 앱의 반환 객체(JSON)로 저장하면 그 타입의 필드 이름을 바꾸는 것만으로 저장 형식이 바뀌고, 이미 저장된 기록은 조용히 null 로 읽힌다
+-- 컬럼으로 두면 형식은 마이그레이션으로만 바뀌고, 상태별 필수값은 DB 가 지킨다
+-- 기존 result(JSONB)는 이 변경 전에 저장된 기록을 읽기 위해서만 남긴다. 기존 기록과 원장은 고치거나 지우지 않는다
+-- 멱등 기록은 금융 거래가 두 번 실행되지 않게 막는 기록이다. 지우면 그 키의 재시도가 새 거래로 처리된다
+ALTER TABLE idempotency_records
+    -- 이번 거래의 전표 번호. 원장에 없는 번호를 가리키지 못한다(FK). 값이 같은지(기장 시각 등)까지는 FK 가 보장하지 않는다
+    ADD COLUMN transaction_id          UUID,
+    -- 취소한 원거래의 전표 번호. 취소일 때만 있다
+    ADD COLUMN original_transaction_id UUID,
+    ADD COLUMN posted_at               TIMESTAMPTZ,
+    -- 거래 직후 계좌 상태. 지금 계좌 행을 다시 읽으면 그 뒤 거래가 반영돼 처음 응답과 달라진다
+    ADD COLUMN account_number          VARCHAR(20),
+    ADD COLUMN owner_name              VARCHAR(50),
+    ADD COLUMN balance_after           NUMERIC(19, 0),
+    ADD COLUMN account_status          VARCHAR(20),
+    ADD COLUMN account_opened_at       TIMESTAMPTZ,
+    ADD CONSTRAINT fk_idempotency_records_transaction
+        FOREIGN KEY (transaction_id) REFERENCES journal_entries (public_id),
+    ADD CONSTRAINT fk_idempotency_records_original_transaction
+        FOREIGN KEY (original_transaction_id) REFERENCES journal_entries (public_id),
+    ADD CONSTRAINT ck_idempotency_records_account_status
+        CHECK (account_status IN ('ACTIVE', 'SUSPENDED', 'CLOSED')),
+    -- 행은 세 상태 중 하나다
+    --   선점: 결과가 없다(result 와 새 컬럼 모두 비어 있음). 같은 트랜잭션 안에서 채우므로 커밋되면 버그다
+    --   이 변경 전 기록: result(JSONB)만 있다
+    --   새 완료 기록: 새 컬럼만 있고 필수값이 모두 있다. 취소면 원거래 번호가 있고, 취소가 아니면 없다
+    ADD CONSTRAINT ck_idempotency_records_result_state CHECK (
+        (transaction_id IS NULL AND original_transaction_id IS NULL AND posted_at IS NULL
+            AND account_number IS NULL AND owner_name IS NULL AND balance_after IS NULL
+            AND account_status IS NULL AND account_opened_at IS NULL)
+        OR
+        (result IS NULL AND transaction_id IS NOT NULL AND posted_at IS NOT NULL
+            AND account_number IS NOT NULL AND owner_name IS NOT NULL AND balance_after IS NOT NULL
+            AND account_status IS NOT NULL AND account_opened_at IS NOT NULL
+            AND (scope = 'CANCEL') = (original_transaction_id IS NOT NULL))
+    );
+
+-- 앱 계정은 선점 칸만 넣고 결과는 새 컬럼에만 채운다. result 는 이제 읽기만 해 INSERT·UPDATE 로 쓸 수 없게 한다
+-- (V13 의 INSERT 는 테이블 단위라 result 도 넣을 수 있었다)
+-- 채운 결과를 덮어쓰지 못하게 하는 건 권한이 아니라 complete() 의 조건(비어 있는 행만)이다. 컬럼 UPDATE 권한은 덮어쓰기도 허용한다
+REVOKE UPDATE (result) ON idempotency_records FROM pocketbank_app;
+REVOKE INSERT ON idempotency_records FROM pocketbank_app;
+GRANT INSERT (scope, idempotency_key, request_hash, created_at) ON idempotency_records TO pocketbank_app;
+GRANT UPDATE (transaction_id, original_transaction_id, posted_at, account_number, owner_name, balance_after,
+              account_status, account_opened_at) ON idempotency_records TO pocketbank_app;
```

`V14__idempotency_result_columns.sql`은 새 파일이라 위 diff에 전체가 있다.

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `IdempotencyStoreTest`(다시 씀) | 실제 입금·이체·취소로 만든 결과를 쓴다(FK). 스냅샷 재생(취소는 원거래 번호까지). 저장은 컬럼에만 하고 JSON 칸은 빈다. **스냅샷이 원장과 같은지**: 기장 시각, 원거래 번호, 작업과 전표 종류, 그 전표에 스냅샷 계좌(이체는 보낸 계좌)의 줄이 있는지. DB 거부: 원거래 번호 없는 취소, 원거래 번호 있는 입금, 원장에 없는 거래번호, 거래 시각 없음. 예전 JSON 재생과 망가진 예전 JSON(서버 오류)도 본다. 예전 행은 앱 계정이 넣을 수 없어 소유자 접속으로 넣고 끝나면 지운다 |
| `IdempotencyStoreConcurrencyTest` | 실제로 커밋한 입금의 결과를 쓰고 끝나면 계좌·원장·기록을 지운다 |
| `IdempotencyTableTest` | 앱 계정은 `result`를 UPDATE도 INSERT도 못 한다(permission denied). JSON과 새 컬럼이 섞인 행은 CHECK가 거부한다(소유자 접속으로 넣어 본다) |
| `TestAccounts` | 멱등 기록을 계좌번호 컬럼, 예전 JSON의 계좌번호, 지울 전표를 가리키는 거래번호로 찾아 전표보다 먼저 지운다 |

## 검증

- **재현:** 테스트를 코드와 함께 썼다. 그래서 V14를 잠시 빼고 돌려, `IdempotencyStoreTest` 23개 전부와 `IdempotencyTableTest` 2개가 실패하는 것을 확인했다. INSERT 권한을 좁히자 앱 계정으로 예전 행을 넣던 테스트 6개가 permission denied로 실패했고, 그 테스트들을 소유자 접속으로 바꿨다.
- **`./gradlew check`:** 종료 코드 0. `test` 485개 통과. 실행 전에 다른 Gradle 실행이 없는 것을 확인했다
- **서브 에이전트 검증:**

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음. CHECK 진리표가 의도대로다 | — |
| SHOULD IMPROVE | 앱 계정이 테이블 단위 INSERT로 `result`를 쓸 수 있다 | INSERT를 선점 칸 네 개로 좁혔다 |
| SHOULD IMPROVE | 원장 대조가 시각·원거래 번호만 본다. 계좌·전표 종류·이체가 빠졌다 | 추가했다 |
| SHOULD IMPROVE | 주석 세 곳이 실제와 다르다(테이블 테스트 설명, 클래스 주석의 이력, 정리 순서의 이유) | 고쳤다 |
| ALTERNATIVE | 덮어쓰기를 BEFORE UPDATE 트리거로 DB에서 막기 / 시각 파라미터를 `OffsetDateTime`으로 / `balance_after >= 0` CHECK | 지금은 `complete()` 조건으로 충분하다. `Timestamp`는 `created_at`과 같은 방식이다 |
| DEFER | 예전 JSON 분기와 `result` 컬럼 제거 | 보존 기간·만료 키 처리 정책이 정해진 뒤 |
| DEFER | 참조 쪽 FK 인덱스. 원장은 지우지 않고 `public_id`도 바꾸지 않아 지금은 필요 없다 | 원장 보관(아카이브) 정책 때 |
| DEFER | `balance_after`와 원장 누계 잔액 대조 | 대사 레슨 |
| KEEP | FK 두 개, `REVOKE UPDATE(result)`, 잔액 scale 0과 시각 마이크로초라 재요청 결과가 처음과 `equals`, 예전 JSON 읽기, 요청 해시·락·트랜잭션 경계 유지 | — |

## 바뀐 파일

```
 M ROADMAP.md
 M src/main/java/com/pocketbank/account/AccountApi.java
 M src/main/java/com/pocketbank/account/domain/AccountService.java
 M src/main/java/com/pocketbank/account/domain/IdempotencyStore.java
 M src/main/java/com/pocketbank/channel/api/AccountController.java
 M src/test/java/com/pocketbank/TestAccounts.java
 M src/test/java/com/pocketbank/account/AccountApiTest.java
 M src/test/java/com/pocketbank/account/IdempotencyTableTest.java
 M src/test/java/com/pocketbank/account/domain/AccountCancelTest.java
 M src/test/java/com/pocketbank/account/domain/AccountConcurrencyTest.java
 M src/test/java/com/pocketbank/account/domain/AccountIdempotencyTest.java
 M src/test/java/com/pocketbank/account/domain/AccountServiceTest.java
 M src/test/java/com/pocketbank/account/domain/IdempotencyStoreConcurrencyTest.java
 M src/test/java/com/pocketbank/account/domain/IdempotencyStoreTest.java
 M src/test/java/com/pocketbank/channel/api/AccountControllerTest.java
?? docs/changes/10-review-fixes-1.md
?? docs/changes/10-review-fixes-2.md
?? src/main/java/com/pocketbank/account/TransactionResult.java
?? src/main/resources/db/migration/V14__idempotency_result_columns.sql
```

# 레슨 11c · ②-d-4 중복 방어 정리: 결과 타입·멱등 저장, 업무 CHECK 검토

- 범위: 남은 Java 중복 방어(R12, R13, R16)를 지우고, 업무 규칙과 겹치는 DB CHECK를 검토한다. 지우기만 하는 정리라 한 묶음으로 끝낸다(사용자 요청: "이렇게 제거하는건 한번에 해줘")
- 상태: 푸시
- 사용자 결정: 업무 규칙과 겹치는 CHECK 3개(`ck_accounts_closed_zero_balance`, `ck_journal_entries_reversal_not_reversed`, `ck_idempotency_records_result_state`)는 셋 다 남긴다. 한 행 안에서 끝나는 선언형 제약이고 운영자 SQL까지 지킨다. 마이그레이션 변경 없음

---

## 지운 것과 이미 막는 곳

| 지운 검사 | 이미 막는 곳 |
|---|---|
| `TransactionResult` 생성자의 거래번호·시각·계좌 null 검사(R12) | 만드는 곳은 `AccountService`(저장한 전표와 계좌에서 읽는다)와 `IdempotencyStore`(결과 칸이 모두 채워진 행만 읽는다) 둘뿐이다 |
| `IdempotencyStore.claim()`의 "결과 없이 커밋된 기록" 검사(R13) | 선점과 `complete()`가 한 트랜잭션이라 결과 없이 커밋되지 않는다. `complete()`는 채운 행이 1개가 아니면 실패한다(남김). DB CHECK도 결과 칸을 전부 비었거나 전부 채운 상태로만 둔다 |
| `TransactionPage`의 `List.copyOf(items)`(R16) | 만드는 곳은 거래 내역 조회 하나이고 `Stream.toList()`가 이미 바꿀 수 없는 목록을 준다 |

## 운영 코드 diff

```diff
# account/TransactionResult.java
@@ -1,18 +1,10 @@
 package com.pocketbank.account;
 
 import java.time.Instant;
-import java.util.Objects;
 import java.util.UUID;
 
 // 돈이 움직인 거래 하나의 결과. 계좌 상태(account)는 이 거래가 끝난 뒤의 값이다
 // transactionId: 이번 거래의 전표 번호. 취소면 새로 남긴 역분개 전표의 번호다. 같은 멱등키로 다시 오면 처음 번호 그대로다
 // originalTransactionId: 취소한 원거래 번호. 취소가 아니면 null
 public record TransactionResult(
-        UUID transactionId, UUID originalTransactionId, Instant postedAt, AccountResult account) {
-
-    public TransactionResult {
-        Objects.requireNonNull(transactionId, "transactionId");
-        Objects.requireNonNull(postedAt, "postedAt");
-        Objects.requireNonNull(account, "account");
-    }
-}
+        UUID transactionId, UUID originalTransactionId, Instant postedAt, AccountResult account) {}
# account/TransactionPage.java
@@ -12,10 +12,6 @@ public record TransactionPage(List<Item> items, Long nextCursor) {
     // 쪽 크기 상한. 범위는 채널계 요청 검증(@Min·@Max)만 거른다. 계정계는 다시 보지 않는다
     public static final int MAX_SIZE = 100;
 
-    public TransactionPage {
-        items = List.copyOf(items);
-    }
-
     // 금액은 항상 양수이고 방향은 type 으로 나타낸다
     // 취소 줄(*_CANCELED)의 transactionNumber 는 역분개 전표 자신의 번호라 원거래와 다르고, 그 번호로는 취소할 수 없다
     public record Item(UUID transactionNumber, Type type, BigDecimal amount, Instant postedAt) {}
# account/domain/IdempotencyStore.java
@@ -61,16 +61,11 @@ class IdempotencyStore {
                         + " FROM idempotency_records WHERE scope = :scope AND idempotency_key = :key")
                 .param("scope", scope.name())
                 .param("key", key)
-                .query((rs, row) -> new Stored(
-                        rs.getString("request_hash"),
-                        rs.getObject("transaction_id", UUID.class) == null ? null : snapshot(rs)))
+                .query((rs, row) -> new Stored(rs.getString("request_hash"), snapshot(rs)))
                 .single();
         if (!stored.requestHash().equals(requestHash)) {
             throw new BusinessException(ErrorCode.IDEMPOTENCY_KEY_REUSED);
         }
-        if (stored.snapshot() == null) {
-            throw new IllegalStateException("idempotency record committed without result: " + scope);
-        }
         return Optional.of(stored.snapshot());
     }
 
@@ -125,7 +120,7 @@ class IdempotencyStore {
                 account);
     }
 
-    // snapshot: 저장된 결과. 선점만 하고 결과가 없으면 null
+    // 커밋된 기록에는 결과가 늘 있다. 선점과 complete() 가 한 트랜잭션이라 결과 없이 커밋되지 않는다
     private record Stored(String requestHash, TransactionResult snapshot) {}
 
     // 키의 범위. ck_idempotency_records_scope 와 같은 값이어야 한다
```

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `IdempotencyStoreTest` | `결과_없이_남은_기록은_서버_오류다`, `거래_결과에는_거래번호_거래_시각_계좌가_반드시_있다` 지움. 결과 칸 CHECK를 보는 테스트(`취소_결과에_원거래_번호가_없으면_DB가_거부한다` 등)는 남는다 |

## 검증

- `./gradlew check` 종료 코드 0, 테스트 472개 통과(지운 테스트 2개만큼 줄어듦)
- 서브 에이전트 리뷰(읽기 전용)
  - MUST FIX: 없음. 서비스 메서드 4개가 각각 `@Transactional`이고 `REQUIRES_NEW`·`noRollbackFor`가 없어 선점과 결과 저장이 늘 함께 커밋되거나 함께 롤백된다. 바깥 호출자가 결과 없는 기록을 볼 경로가 없다
  - SHOULD IMPROVE(반영 안 함): `Stored` 주석을 SELECT 쪽으로 옮기면 더 잘 보인다는 의견. 레코드 정의에 두어도 뜻이 같아 그대로 둔다
  - KEEP
    - `complete()`의 "채운 행이 1개가 아니면 실패" 검사: 결과가 빠진 채 커밋되는 것을 막는 유일한 Java 검사다
    - 업무 CHECK 3개(사용자 결정)
    - `IdempotencyKey`의 null·빈 문자열 검사, `getLines()`의 복사(②-d-2 사용자 결정)

## 바뀐 파일

- `src/main/java/com/pocketbank/account/TransactionResult.java`
- `src/main/java/com/pocketbank/account/TransactionPage.java`
- `src/main/java/com/pocketbank/account/domain/IdempotencyStore.java`
- `src/test/java/com/pocketbank/account/domain/IdempotencyStoreTest.java`
- `docs/changes/11c-closing-2d-4.md`, `ROADMAP.md`

## 남은 작업

- 중복 방어 정리(②-d)는 여기서 끝난다
- ③ 마감 로직: 지난 영업일만 마감, 마감 잔액 = 시작 잔액 ± 변동, 앞날 마감 잔액과 이어짐, 합계가 원장과 같음, 헤더·상세를 한 트랜잭션에, 시산 불일치면 마감하지 않고 ERROR, 밀린 날 따라잡기

# 레슨 9 · ③ 입금·출금·이체·취소에 멱등키 연결

- 범위: `AccountService`에 키가 있는 거래 메서드(`deposit/withdraw/transfer/cancel(IdempotencyKey, …)`). 키 선점 → 처리 → 결과 저장이 한 트랜잭션. HTTP 헤더와 `AccountApi` 전환은 ④
- 상태: 커밋 전
- 파일: 운영 2개(`AccountService`, 새 `IdempotencyKey`), 테스트 4개(새 `AccountIdempotencyTest`, `AccountConcurrencyTest`, `AccountServiceTest`·`AccountCancelTest`의 `@Import`에 한 줄)

---

## 실제 흐름

```
앱 → 출금 3,000원 (키 K) → 서버 처리·커밋 → 응답이 네트워크에서 사라짐
앱 → 출금 3,000원 (키 K) 다시 → 선점 충돌 → 저장된 결과(잔액 7,000) 그대로. 돈은 한 번만 나감
앱 → 출금 2,000원 (키 K)    → 422 IDEMPOTENCY_KEY_REUSED, 아무것도 처리 안 함
```

- 같은 키로 8건이 동시에 와도 1건만 처리되고 8건 모두 같은 결과(잔액 7,000)를 받는다(레슨 9 통과 기준).
- 잔액 부족으로 거부된 요청은 기록도 롤백된다. 입금 뒤 같은 키로 다시 보내면 처리된다(사용자 결정).
- 레슨 8a에서 남은 문제도 풀렸다: 같은 키로 취소를 다시 보내면 `TRANSACTION_ALREADY_CANCELED`(422)가 아니라 첫 결과를 받는다.

## 설계

- **구조:** 키가 있는 메서드가 트랜잭션 입구다. `once()`가 선점 → (처음이면) 기존 키 없는 로직 → 결과 저장. 키 없는 메서드는 같은 트랜잭션 안에서 바로 불려 프록시를 거치지 않는다. 지금은 `AccountApi`가 아직 키 없는 메서드를 부른다(④에서 전환).
- **`IdempotencyKey` 타입:** `deposit(String, String, BigDecimal)`이면 키와 계좌번호를 바꿔 넣어도 컴파일된다. 빈 키는 거부한다(빈 키를 받으면 키를 안 보낸 모든 요청이 키 하나를 같이 쓴다). 길이·문자 형식은 ④에서 HTTP 입구가 본다.
- **요청 내용:** 작업별 record(`MoneyRequest`, `TransferRequest`, `CancelRequest`). 입금과 출금은 같은 record지만 키 범위(scope)가 달라 섞이지 않는다.
- **잠금 순서:** 멱등 키 → (취소는 원전표) → 계좌(계좌번호 순서). 같은 키의 뒤 요청은 선점에서 기다려 계좌 락까지 가지 않고, 계좌 락을 쥔 채 키를 기다리는 경로가 없다.
- **재생 의미:** 첫 처리 때의 잔액 스냅샷을 돌려준다. 그 뒤 계좌가 해지돼도 같은 키면 예전 성공을 돌려준다(IETF 초안의 "첫 응답 재생").

### 함정(재현): 금액 정규화가 메모리를 다 썼다

요청 해시는 금액 검증보다 먼저 만든다. 처음에는 `1000`과 `1000.00`을 같게 만들려고 `stripTrailingZeros().toPlainString()`을 썼는데, `1E+100000000`이면 지수를 풀어 1억 자 문자열을 만든다. 테스트에서 **`OutOfMemoryError`**가 났다(`1E+2147483647`도 같음). 계좌 엔티티는 이미 같은 이유로 `setScale` 전에 상한을 먼저 보는데(레슨 3), 해시가 그 앞에 끼어들며 같은 구멍이 다시 생겼다. `toString()`은 지수 표기(`1E+3`)를 유지해 입력 길이만큼만 나오고, 같은 값이면 같은 문자열이다. 아직 운영 데이터가 없어 해시 형식을 바꿔도 된다.

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
index b6effb9..11cb5d7 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
@@ -1,6 +1,8 @@
 package com.pocketbank.account.domain;
 
 import com.pocketbank.account.AccountResult;
+import com.pocketbank.account.IdempotencyKey;
+import com.pocketbank.account.domain.IdempotencyStore.Scope;
 import com.pocketbank.account.domain.JournalEntryEntity.EntryType;
 import com.pocketbank.account.domain.JournalLineEntity.LedgerAccount;
 import com.pocketbank.account.domain.JournalLineEntity.Side;
@@ -12,9 +14,11 @@ import java.time.Instant;
 import java.time.LocalDate;
 import java.util.HashMap;
 import java.util.Map;
+import java.util.Optional;
 import java.util.SortedMap;
 import java.util.TreeMap;
 import java.util.UUID;
+import java.util.function.Supplier;
 import org.springframework.stereotype.Service;
 import org.springframework.transaction.annotation.Transactional;
 
@@ -25,19 +29,87 @@ public class AccountService {
     private final AccountRepository accountRepository;
     private final JournalEntryRepository journalEntryRepository;
     private final DailyTransferLimit dailyTransferLimit;
+    private final IdempotencyStore idempotencyStore;
     private final Clock clock;
 
     public AccountService(
             AccountRepository accountRepository,
             JournalEntryRepository journalEntryRepository,
             DailyTransferLimit dailyTransferLimit,
+            IdempotencyStore idempotencyStore,
             Clock clock) {
         this.accountRepository = accountRepository;
         this.journalEntryRepository = journalEntryRepository;
         this.dailyTransferLimit = dailyTransferLimit;
+        this.idempotencyStore = idempotencyStore;
         this.clock = clock;
     }
 
+    // 멱등키가 있는 돈 거래(레슨 9 사용자 결정). 같은 키로 다시 오면 처리하지 않고 첫 결과를 돌려준다
+    // 키 선점·처리·결과 저장이 한 트랜잭션이다. 업무 오류면 함께 롤백돼 같은 키로 다시 오면 새로 처리한다
+    // 잠금 순서: 멱등 키(선점) → 계좌. 같은 키의 뒤 요청은 선점에서 기다려 계좌 락까지 가지 않는다
+    @Transactional
+    public AccountResult deposit(IdempotencyKey key, String accountNumber, BigDecimal amount) {
+        return once(
+                Scope.DEPOSIT,
+                key,
+                new MoneyRequest(accountNumber, normalize(amount)),
+                () -> deposit(accountNumber, amount));
+    }
+
+    @Transactional
+    public AccountResult withdraw(IdempotencyKey key, String accountNumber, BigDecimal amount) {
+        return once(
+                Scope.WITHDRAWAL,
+                key,
+                new MoneyRequest(accountNumber, normalize(amount)),
+                () -> withdraw(accountNumber, amount));
+    }
+
+    @Transactional
+    public AccountResult transfer(
+            IdempotencyKey key, String fromAccountNumber, String toAccountNumber, BigDecimal amount) {
+        return once(
+                Scope.TRANSFER,
+                key,
+                new TransferRequest(fromAccountNumber, toAccountNumber, normalize(amount)),
+                () -> transfer(fromAccountNumber, toAccountNumber, amount));
+    }
+
+    @Transactional
+    public AccountResult cancel(IdempotencyKey key, String accountNumber, UUID transactionNumber) {
+        return once(
+                Scope.CANCEL,
+                key,
+                new CancelRequest(accountNumber, transactionNumber),
+                () -> cancel(accountNumber, transactionNumber));
+    }
+
+    // 같은 클래스의 @Transactional 메서드를 부르지만 이미 이 트랜잭션 안이라 프록시를 거치지 않아도 된다
+    private AccountResult once(Scope scope, IdempotencyKey key, Record request, Supplier<AccountResult> work) {
+        Optional<AccountResult> replay = idempotencyStore.claim(scope, key.value(), request);
+        if (replay.isPresent()) {
+            return replay.get();
+        }
+        AccountResult result = work.get();
+        idempotencyStore.complete(scope, key.value(), result);
+        return result;
+    }
+
+    // 요청 해시용 금액 표기. 1000 과 1000.00 은 같은 요청이라 같은 문자열(1E+3)이 된다
+    // 함정: toPlainString 으로 지수를 풀면 안 된다. 해시는 금액 검증보다 먼저 만들어, 1E+100000000 이 1억 자 문자열이 되어
+    // OutOfMemoryError 가 났다(재현: AccountIdempotencyTest). toString 은 지수 표기를 유지해 입력 길이만큼만 나온다
+    private static String normalize(BigDecimal amount) {
+        return amount == null ? null : amount.stripTrailingZeros().toString();
+    }
+
+    // 멱등 기록의 요청 내용. 필드 이름과 순서가 해시에 들어가 바꾸면 예전 기록과 다른 요청이 된다(IdempotencyStore.hash)
+    private record MoneyRequest(String accountNumber, String amount) {}
+
+    private record TransferRequest(String fromAccountNumber, String toAccountNumber, String amount) {}
+
+    private record CancelRequest(String accountNumber, UUID transactionNumber) {}
+
     // readOnly 로 두면 nextval·INSERT 가 "read-only transaction" 오류로 실패한다 (AccountServiceTest 가 확인)
     // 시퀀스 번호는 롤백돼도 되돌아가지 않아 계좌번호에 빈칸이 생길 수 있다. 정상이다
     @Transactional
```

```java
package com.pocketbank.account;

import java.util.Objects;

// 클라이언트가 요청마다 보내는 멱등키(레슨 9). String 대신 타입을 둬 deposit(키, 계좌번호, 금액)에서 키와 계좌번호를 바꿔 넣지 못하게 한다
// 형식(길이·허용 문자) 검증은 HTTP 입구(채널계)가 한다. 여기서는 비어 있지 않은지만 본다
// 빈 키를 받으면 키를 안 보낸 모든 요청이 키 하나를 같이 써서 남의 결과를 받는다
public record IdempotencyKey(String value) {

    public IdempotencyKey {
        Objects.requireNonNull(value, "value");
        if (value.isBlank()) {
            throw new IllegalArgumentException("idempotency key must not be blank");
        }
    }
}
```

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `AccountIdempotencyTest` (새) | 같은 키로 입금·출금·이체를 다시 보내면 한 번만 / 같은 키로 취소를 다시 보내면 422가 아니라 첫 결과 / 같은 키에 금액·계좌가 다르면 `IDEMPOTENCY_KEY_REUSED`, 처리 안 함 / 금액 표기만 다르면 같은 요청 / 작업이 다르면 따로 / 지수가 큰 금액(`1E+100000000`, `1E+2147483647`)도 5초 안에 `INVALID_AMOUNT` |
| `AccountConcurrencyTest` | 같은 키 동시 출금 8건 → 출금 1번, 모두 같은 결과 / 업무 오류 뒤 같은 키 재시도는 새로 처리. 정리에서 멱등 기록도 소유자 접속으로 지운다(계좌 정리가 실패해도) |
| `AccountServiceTest`, `AccountCancelTest` | `@Import`에 `IdempotencyStore` |

## 검증

- **재현 → 수정:** 테스트를 먼저 써 컴파일 실패 → 구현 → 통과
- **변이:** `once()`가 멱등 기록을 건너뛰게 하면 8개 실패(출금 7,000이어야 할 잔액이 4,000, 이체 두 번, 취소 재시도 422, 동시 출금 7건이 잔액 부족) → 되돌림
- **MUST FIX 재현:** 지수가 큰 금액 2건 `OutOfMemoryError` → `toString()` → `INVALID_AMOUNT`
- **`./gradlew check --rerun-tasks`:** 종료 코드 0, 테스트 376개 통과

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 금액 정규화(`toPlainString`)가 검증보다 먼저 돌아 큰 지수로 메모리를 다 쓴다 | 재현 테스트 + `toString()` |
| SHOULD IMPROVE | 테스트 주석이 엉뚱한 메서드 위로 밀림 / 계좌 정리가 실패하면 멱등 기록이 남음 / 빈 키 허용 | 주석 위치, try/finally, `isBlank` 거부 |
| ALTERNATIVE → ④에서 반영(사용자 결정) | 키 없는 공개 메서드를 없애고 `@Transactional` 없는 private 구현(`performWithdrawal` 등)으로. 자기 호출에서 트랜잭션 속성이 조용히 무시되는 일이 없고, 키 없이 돈을 움직이는 공개 경로가 사라진다. `AccountApi`가 아직 키 없는 메서드를 불러 ③에서는 못 바꾼다. 테스트 약 130곳을 키 있는 호출로 바꾸는 일은 테스트 정리로 한 묶음에 | ④ |
| DEFER | 키 범위에 고객이 없다(인증 레슨 22) — 같은 키·계좌·금액을 알면 저장된 결과(예금주 이름·잔액)를 받는다 / 결과에 개인정보가 남는다(보관 기간 정리) / 같은 키를 기다리는 요청도 3초 상한 → 409(다시 보내면 결과) | 이후 |
| KEEP | 자기 호출로도 한 트랜잭션, 선점은 계좌 엔티티를 올리지 않음, 잠금 순서, 재생 의미, 취소 재시도 해결 | — |

## 바뀐 파일

```
 M src/main/java/com/pocketbank/account/domain/AccountService.java
 M src/test/java/com/pocketbank/account/domain/AccountCancelTest.java
 M src/test/java/com/pocketbank/account/domain/AccountConcurrencyTest.java
 M src/test/java/com/pocketbank/account/domain/AccountServiceTest.java
?? src/main/java/com/pocketbank/account/IdempotencyKey.java
?? src/test/java/com/pocketbank/account/domain/AccountIdempotencyTest.java
 M ROADMAP.md
 M docs/changes/09-idempotency.md
?? docs/changes/09-idempotency-3.md
```

## 남은 작업

④ HTTP `Idempotency-Key` 헤더(입금·출금·이체·취소 필수, 없거나 형식이 틀리면 400), `AccountApi`를 키 있는 메서드로 전환, 키 없는 메서드 좁히기

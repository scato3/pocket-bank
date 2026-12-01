# 레슨 9 · ④-b 키 없는 돈 거래 메서드 정리

- 범위: `AccountService`의 키 없는 공개 메서드(`deposit/withdraw/transfer/cancel(…)`)를 `@Transactional` 없는 private 구현(`performDeposit` 등)으로. 테스트 호출 약 136곳을 키 있는 호출로(테스트 정리 한 묶음). 레슨 9 마지막 묶음
- 상태: 커밋 전
- 사용자 결정(③ 검토 때): 키 없는 public 메서드를 없애고 private 구현으로
- 파일: 운영 1개(`AccountService`), 테스트: 새 `TestIdempotencyKeys`, `TestAccounts` 정리, 호출만 바뀐 7개(`AccountServiceTest` 65, `AccountCancelTest` 28, `AccountConcurrencyTest` 22, `TransactionHistoryQueryTest` 15, `LedgerReconciliationTest` 6, `AccountIdempotencyTest`, `AccountApiTest`). 한도를 넘은 이유: 운영 메서드를 없애는 순간 모든 호출이 함께 바뀌어야 컴파일된다

---

## 무엇이 바뀌나

```java
@Transactional                                   // 트랜잭션 입구는 이것 하나
public AccountResult withdraw(IdempotencyKey key, String accountNumber, BigDecimal amount) {
    return once(Scope.WITHDRAWAL, key, new MoneyRequest(…), () -> performWithdrawal(accountNumber, amount));
}

private AccountResult performWithdrawal(String accountNumber, BigDecimal amount) { …잠금·잔액·원장… }
```

- **자기 호출 함정이 없다:** 전에는 키 있는 `@Transactional` 메서드가 키 없는 `@Transactional` 메서드를 같은 클래스에서 불렀다. 프록시를 거치지 않아 안쪽 어노테이션은 장식이었고, 나중에 `readOnly`·`REQUIRES_NEW` 같은 속성을 붙이면 조용히 무시된다. 이제 안쪽은 private에 어노테이션이 없다.
- **멱등 처리를 건너뛰는 공개 경로가 없다:** 돈이 움직이는 공개 메서드는 키를 받는 것뿐이다. 컴파일러가 막는다.
- **테스트 정리:** `TestAccounts.delete`가 계좌의 멱등 기록도 지운다(결과 JSON의 `accountNumber`로 찾는다, 소유자 접속). 커밋 경로 테스트가 키를 따로 추적하지 않아도 된다.

### 함정: 테스트 시계가 읽는 횟수

자정 경계 테스트 2개가 실패했다. `StepClock`은 읽을 때마다 넣어 둔 시각을 하나씩 꺼내는데(레슨 8 자정 버그 재현용), 이제 이체 앞에서 멱등 기록(`created_at`)이 시계를 한 번 먼저 읽는다. 테스트 앞에 멱등 기록용 시각을 하나 더 넣었다. 첫 테스트의 판별력("이체가 시계를 두 번 읽으면 자정 뒤 시각이 전표에 남는다")은 그대로다.

| 다른 방식 | 판단 |
|---|---|
| V14로 `created_at DEFAULT now()`를 두고 앱이 넣지 않기 | 테스트가 읽는 횟수에 묶이지 않는다. 다만 ①에서 V1 원칙(시각은 앱이 Clock으로)에 맞춰 기본값을 뺐고, 보관 기간 정리를 앱 시계로 판단하면 시계가 둘이 된다. 정리 작업을 만들 때 다시 본다 |
| `StepClock`에 "N번째 읽기부터" API | 테스트 도구만 바뀐다. 지금은 앞에 값 하나를 넣는 것으로 충분하다 |
| ArchUnit으로 "돈 메서드는 `IdempotencyKey`를 받는다" 고정 | 지금은 키 없는 메서드가 private이라 컴파일러가 막는다 |

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
index 11cb5d7..22b26c4 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
@@ -54,7 +54,7 @@ public class AccountService {
                 Scope.DEPOSIT,
                 key,
                 new MoneyRequest(accountNumber, normalize(amount)),
-                () -> deposit(accountNumber, amount));
+                () -> performDeposit(accountNumber, amount));
     }
 
     @Transactional
@@ -63,7 +63,7 @@ public class AccountService {
                 Scope.WITHDRAWAL,
                 key,
                 new MoneyRequest(accountNumber, normalize(amount)),
-                () -> withdraw(accountNumber, amount));
+                () -> performWithdrawal(accountNumber, amount));
     }
 
     @Transactional
@@ -73,7 +73,7 @@ public class AccountService {
                 Scope.TRANSFER,
                 key,
                 new TransferRequest(fromAccountNumber, toAccountNumber, normalize(amount)),
-                () -> transfer(fromAccountNumber, toAccountNumber, amount));
+                () -> performTransfer(fromAccountNumber, toAccountNumber, amount));
     }
 
     @Transactional
@@ -82,10 +82,11 @@ public class AccountService {
                 Scope.CANCEL,
                 key,
                 new CancelRequest(accountNumber, transactionNumber),
-                () -> cancel(accountNumber, transactionNumber));
+                () -> performCancel(accountNumber, transactionNumber));
     }
 
-    // 같은 클래스의 @Transactional 메서드를 부르지만 이미 이 트랜잭션 안이라 프록시를 거치지 않아도 된다
+    // perform… 은 위 키 있는 메서드의 트랜잭션 안에서만 불린다. 같은 클래스 안에서 부르면 프록시를 거치지 않아,
+    // 거기에 @Transactional 속성(readOnly 등)을 붙여도 조용히 무시된다
     private AccountResult once(Scope scope, IdempotencyKey key, Record request, Supplier<AccountResult> work) {
         Optional<AccountResult> replay = idempotencyStore.claim(scope, key.value(), request);
         if (replay.isPresent()) {
@@ -122,21 +123,19 @@ public class AccountService {
         return toResult(saved);
     }
 
-    // 잔액 변경과 원장 저장을 한 트랜잭션으로 묶는다. 원장 저장이 실패하면 잔액 변경도 롤백된다
+    // 잔액 변경과 원장 저장은 키 있는 메서드가 연 한 트랜잭션 안에서 일어난다. 원장 저장이 실패하면 잔액 변경도 롤백된다
     // 트랜잭션이 없으면 조회가 끝난 계좌는 영속성 컨텍스트에서 떨어져 잔액 변경이 저장되지 않고, 이를 save 로 메우면
     // 그 save 가 따로 커밋돼 원장 저장이 실패해도 잔액만 늘어난다 (AccountServiceTest 가 두 경우 모두 확인)
     // 잠그고 읽는다. 락 없이 읽으면 동시 입금이 같은 잔액에 더해 한쪽 변경이 사라진다(AccountConcurrencyTest)
-    @Transactional
-    public AccountResult deposit(String accountNumber, BigDecimal amount) {
+    private AccountResult performDeposit(String accountNumber, BigDecimal amount) {
         AccountEntity account = lockAccount(accountNumber);
         BigDecimal won = account.deposit(amount);
         journalEntryRepository.save(JournalEntryEntity.deposit(account.getId(), won, Instant.now(clock)));
         return toResult(account);
     }
 
-    // 트랜잭션과 락이 필요한 이유는 deposit 과 같다
-    @Transactional
-    public AccountResult withdraw(String accountNumber, BigDecimal amount) {
+    // 트랜잭션과 락이 필요한 이유는 performDeposit 과 같다
+    private AccountResult performWithdrawal(String accountNumber, BigDecimal amount) {
         AccountEntity account = lockAccount(accountNumber);
         BigDecimal won = account.withdraw(amount);
         journalEntryRepository.save(JournalEntryEntity.withdrawal(account.getId(), won, Instant.now(clock)));
@@ -147,8 +146,7 @@ public class AccountService {
     // 기다려 데드락이 난다(재현 기록: docs/changes/06-transfer-2.md, 양방향 100건 중 82건 40P01)
     // 순서는 모든 거래가 같기만 하면 된다. 잠그기 전에는 id 를 모르니 유일한 계좌번호를 쓴다
     // 함정: 여러 계좌를 잠그는 곳은 모두 계좌번호 순서를 쓴다. id 순서는 계좌번호 순서와 다를 수 있어 섞으면 다시 데드락이 난다
-    @Transactional
-    public AccountResult transfer(String fromAccountNumber, String toAccountNumber, BigDecimal amount) {
+    private AccountResult performTransfer(String fromAccountNumber, String toAccountNumber, BigDecimal amount) {
         if (fromAccountNumber.equals(toAccountNumber)) {
             throw new BusinessException(ErrorCode.SAME_ACCOUNT_TRANSFER);
         }
@@ -177,8 +175,7 @@ public class AccountService {
     // 잠금 순서: 원전표 → 관련 계좌(계좌번호 순서, transfer 와 같다). 이체 취소는 상대 계좌를 원전표에서 알아야 해 전표를 먼저 잠근다
     // 동시 취소는 원전표 잠금에서 줄을 서고, 뒤 요청은 REVERSED 를 읽어 거부된다. 전표를 잠그는 건 취소뿐이라 다른 거래와
     // 잠금 순서가 엇갈리지 않는다
-    @Transactional
-    public AccountResult cancel(String accountNumber, UUID transactionNumber) {
+    private AccountResult performCancel(String accountNumber, UUID transactionNumber) {
         JournalEntryEntity original = journalEntryRepository
                 .findForUpdateByPublicId(transactionNumber)
                 .orElseThrow(() -> new BusinessException(ErrorCode.TRANSACTION_NOT_FOUND));
```

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `TestIdempotencyKeys` (새) | 요청마다 새 키 |
| `TestAccounts` | 계좌의 멱등 기록도 지운다 |
| `AccountServiceTest`, `AccountCancelTest`, `AccountConcurrencyTest`, `TransactionHistoryQueryTest`, `LedgerReconciliationTest` | 키 있는 호출로(기계적). `AccountConcurrencyTest`는 키 추적 정리 코드를 지움 |
| `AccountServiceTest` 자정 경계 2개 | 멱등 기록이 먼저 읽는 시각을 하나 더 넣음 |
| `AccountIdempotencyTest`, `AccountApiTest` | 공용 `newKey()` |

## 검증

- **`./gradlew check --rerun-tasks`:** 종료 코드 0, 테스트 386개 통과
- 지운 메서드를 부르는 곳 0건(컴파일로 확인)

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음 | — |
| SHOULD IMPROVE | `perform…` 주석이 "(@Transactional 없음, private)"으로 코드를 다시 적음 | 이유만 남김 |
| SHOULD IMPROVE | 테스트 도우미 주석이 사실과 다름("한 테스트만 키를 직접 만든다") | 고침 |
| SHOULD IMPROVE → ALTERNATIVE | 자정 테스트가 시계 읽는 횟수에 묶임 | 위 표. 지금 구조 유지 |
| ALTERNATIVE | 멱등 기록을 결과의 계좌번호로 지우면, 받는 계좌만 정리 목록에 넣은 테스트는 기록이 남는다(키가 UUID라 해는 없음) | — |
| KEEP | `@Transactional` 경계가 옮겨져도 "트랜잭션 밖에서 입금하면 함께 커밋" 테스트들은 키 있는 메서드(프록시)를 불러 계속 유효, 개설·정지·해지는 그대로 | — |

## 레슨 9 통과 기준

| 기준 | 확인한 테스트 |
|---|---|
| 같은 키로 동시에 두 번 보내도 출금은 1번, 두 번째도 같은 결과 | `AccountConcurrencyTest`(같은 키 8건 동시, 출금 1번, 8건 모두 잔액 7,000), `IdempotencyStoreConcurrencyTest` |
| 같은 키에 내용이 다르면 422, 아무것도 처리 안 함 | `AccountIdempotencyTest`(금액·계좌가 다르면 `IDEMPOTENCY_KEY_REUSED`, 잔액 그대로), `AccountControllerTest`(HTTP 422) |

## 바뀐 파일

```
 M src/main/java/com/pocketbank/account/domain/AccountService.java
 M src/test/java/com/pocketbank/TestAccounts.java
 M src/test/java/com/pocketbank/account/AccountApiTest.java
 M src/test/java/com/pocketbank/account/domain/AccountCancelTest.java
 M src/test/java/com/pocketbank/account/domain/AccountConcurrencyTest.java
 M src/test/java/com/pocketbank/account/domain/AccountIdempotencyTest.java
 M src/test/java/com/pocketbank/account/domain/AccountServiceTest.java
 M src/test/java/com/pocketbank/account/domain/LedgerReconciliationTest.java
 M src/test/java/com/pocketbank/account/domain/TransactionHistoryQueryTest.java
?? src/test/java/com/pocketbank/TestIdempotencyKeys.java
 M ROADMAP.md
 M docs/changes/09-idempotency.md
?? docs/changes/09-idempotency-5.md
```

## 남은 작업

레슨 9 완료. 범위 밖으로 남긴 것: 정지·해지 재요청 422 오해, 계좌 개설 재시도로 계좌가 둘 생김, 멱등 기록 보관 기간 정리(결과에 예금주 이름), 인증 뒤 키 범위(레슨 22). 다음은 레슨 10

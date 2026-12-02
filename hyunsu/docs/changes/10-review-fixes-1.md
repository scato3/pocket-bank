# 레슨 10 · 레슨 11 전 보완 ①-a 거래 결과에 거래번호

- 범위: 입금·출금·이체·취소가 이번 거래의 거래번호를 돌려준다. 계정계 안의 결과 타입과 멱등 저장 형식만 바꾼다. HTTP 응답은 그대로다(①-b에서 바꾼다)
- 상태: 커밋 전
- 사용자 지정(전체 코드 리뷰 SHOULD IMPROVE 1번):
  - 거래 결과에 `transactionId`를 넣는다.
  - `AccountResult`와 `TransactionResult`의 책임을 나눈다.
  - 취소는 원거래 번호와 역분개 거래번호를 구분한다.
  - 멱등 재요청은 최초 거래번호를 돌려준다.
  - JSONB 멱등 결과와의 호환성을 검토한다.
- 사용자 결정:
  - `TransactionResult`가 `AccountResult`를 감싼다.
  - 멱등 기록에는 `TransactionResult`를 그대로 저장한다(버전 칸 없음). 예전 형식은 보존 기간 동안만 읽고, 기간이 지나면 그 분기를 지운다(expand → contract). 원장과 기존 기록은 마이그레이션하지 않는다.
  - 처음에는 `"v":2` 버전 칸을 붙였다가 사용자 지적으로 뺐다. 버전 칸은 형식이 계속 쌓일 것처럼 보이고, 지울 시점도 정해 두지 않았다.
  - 저장 전용 DTO나 추가 추상화는 들이지 않는다(사용자 결정).
  - HTTP 응답은 거래와 계좌를 나눈다(①-b, 호환되지 않는 변경).
  - 선택지 제목에 "예전 기록은 거래번호 찾기"라고 잘못 적었다. 예전 기록에서 거래번호를 믿을 만하게 찾을 방법이 없어, 설명에 적은 대로 null과 WARN으로 했다.
- 파일:
  - 운영 5개: `TransactionResult`(새 파일), `AccountService`, `AccountApi`, `IdempotencyStore`, `AccountController`(`.account()`만)
  - 테스트 7개
  - 2~3개를 넘는 이유: 반환 타입 하나가 서비스 → 정문 → 컨트롤러로 이어지고, 테스트는 그 반환값을 쓰는 곳만 바꿨다

---

## 전후

```
전: deposit(...)  → AccountResult{accountNumber, ownerName, balance, status, openedAt}
후: deposit(...)  → TransactionResult{transactionId, originalTransactionId=null, postedAt, account=AccountResult{...}}
    cancel(..., 원거래번호) → TransactionResult{transactionId=역분개 전표 번호, originalTransactionId=원거래번호, ...}
```

- 거래번호는 전표의 `publicId`다. `JournalEntryEntity.create`에서 저장 전에 정해지고, `postedAt`도 그때 마이크로초로 잘린다. 새 전표는 id가 비어 있어 `save`가 persist를 하고 같은 객체를 돌려준다(서브 에이전트 확인). 그래서 저장 뒤에 다시 읽지 않는다.
- 이체는 지금처럼 보낸 계좌의 결과를 돌려준다. 거래번호는 전표 하나라 양쪽이 같다.
- 개설·정지·재개·해지는 거래(전표)가 없어 `AccountResult` 그대로다.

## 멱등 기록이란

- 멱등 기록은 단순 조회 캐시가 아니다. **금융 거래가 두 번 실행되는 것을 막는 기록**이다.
  - 같은 키로 다시 온 요청이 이 기록을 보고 돈을 다시 움직이지 않는다.
  - 기록이 없어지거나 읽히지 않으면 재시도가 새 거래로 처리돼 입금·출금·이체가 두 번 일어난다.
- 저장된 결과는 첫 처리 때 클라이언트에게 준 응답이다. 재시도에도 같은 응답을 돌려줘서, 클라이언트가 거래가 한 번만 일어났다고 확인할 수 있게 한다.
- 그래서 기록을 지우거나 예전 형식 지원을 없애는 일은 **보존 기간과 만료된 키의 처리 정책**(만료된 키로 다시 오면 거부할지, 새 요청으로 볼지)이 정해진 뒤에만 한다(사용자 결정).

## 멱등 저장 형식

> 이 절의 JSON 저장 방식은 ①-c(`10-review-fixes-3.md`)에서 정형 컬럼으로 바뀌었다. 계정계 결과 타입을 그대로 저장하면 결합이 강하다는 사용자 지적 때문이다. 아래는 ①-a 시점의 기록이다.

| 저장된 값 | 읽을 때 |
|---|---|
| `{"transactionId", "originalTransactionId", "postedAt", "account":{...}}`(새 기록) | 그대로 `TransactionResult` |
| `account` 칸 없이 계좌 칸이 맨 위에 있는 JSON(이번 변경 전 기록) | `TransactionResult(null, null, null, account)` + WARN(작업 종류만, 키·계좌번호 없음) |
| 필수 칸이 빠짐(새 모양: `transactionId`·`postedAt`·`account`와 계좌 안의 다섯 칸, 취소면 `originalTransactionId`도 / 예전 모양: `accountNumber`·`ownerName`·`balance`·`status`·`openedAt`), `account`가 null, JSON 객체가 아님 | `IllegalStateException`(500). 틀린 결과를 조용히 돌려주지 않는다 |

- 두 모양 모두 필수 칸을 하나씩 확인한다. `account` 칸이 없다는 이유만으로 예전 모양이라고 판단하지 않는다(사용자 지정). 그러지 않으면 망가진 기록이 다른 모양으로 읽히고, 모르는 필드를 무시하는 mapper가 빈 값을 채워 조용히 응답한다.
- 저장할 때도 같은 규칙으로 검사한다. 거래번호·거래 시각이 없거나, 취소인데 원거래 번호가 없으면 저장하지 않는다.
- `TransactionResult`의 `account`는 null을 허용하지 않는다(생성자에서 거부). 예전 기록도 계좌 결과는 있다.
- 예전 모양의 필수 칸은 그때 저장한 모양을 고정한 목록이다. 앞으로 `AccountResult`가 바뀌어도 고치지 않는다.
- 새 모양은 `account` 안의 칸(계좌번호·이름·잔액·상태·개설 시각)까지 확인한다. 지금은 예전 모양과 목록이 같지만 상수를 따로 둔다. `AccountResult`가 바뀌면 새 모양 목록만 고친다(서브 에이전트 MUST FIX).
- 모양은 JSON 트리로 구분하지만, 값은 원문에서 읽는다. 트리는 소수를 `double`로 만든다(서브 에이전트가 Jackson 3.1.7로 확인). 지금 잔액은 정수라 문제가 없지만, 변경 전 `readValue`와 성질을 맞춘다.

- 원장(`journal_entries`)은 바뀌지 않는다. 거래번호(`public_id`)는 V12부터 있었다.
- **예전 기록을 지우지 않는 이유:** 멱등 기록을 지우는 마이그레이션은 배포 직전에 보낸 요청이 재시도로 다시 올 때 돈을 두 번 움직인다.
- **예전 형식 분기를 지우는 시점:** 멱등 기록 보존 기간과 만료된 키의 처리 정책이 정해지고(기존 로드맵), 이번 변경 전 기록이 그 기간을 넘겨 남지 않을 때.
- **함정:** 결과를 `TransactionResult` 그대로 저장한다. 필드를 바꾸면 저장 형식도 바뀌고, 이 mapper는 모르는 필드를 무시해(Jackson 3 `FAIL_ON_UNKNOWN_PROPERTIES` 기본 false) 이름을 바꾸면 이미 저장된 기록의 그 값이 조용히 null이 된다. 바꿀 때는 같은 방식(예전 모양도 읽기 → 기간 뒤 삭제)을 따른다.
- 요청 해시(`v1:` 접두사)는 그대로다. 바뀐 건 결과 형식이다.
- 같은 키로 다시 오면 처음 결과와 `equals`가 같다. UUID와 Instant는 문자열로 오가도 값이 같고, 잔액은 scale 0으로 맞춰져 있어 `BigDecimal` 비교도 같다.

## 남아 있는 `"v":2` 기록 확인 (사용자 지정)

- 로컬 DB(docker compose, 이름 있는 볼륨)의 `idempotency_records`는 0건이다. v:2 형태도 없다.
  - 컨테이너가 멈춰 있어 잠깐 켜고 조회한 뒤 다시 멈췄다. 접속 정보는 `.env`를 읽지 않고 컨테이너 안의 환경변수로 넣었다.
- v:2를 쓰던 코드는 이 PC의 작업 트리에만 있었고 커밋·푸시한 적이 없다. 테스트 DB는 테스트마다 새로 만드는 컨테이너다. 그래서 v:2 기록이 남아 있을 수 있는 환경은 없고, 재생 검증도 할 대상이 없다.
- 혹시 남아 있어도 지금 코드는 새 모양으로 읽는다. 모르는 `v` 칸은 무시되고 필수 칸은 같다.

## 설계 비교 (사용자 결정)

| 방식 | 판단 |
|---|---|
| **`TransactionResult`가 계좌를 감쌈** | **채택.** 계좌 상태와 거래 결과의 책임이 나뉜다. 거래가 아닌 API는 `AccountResult` 그대로다 |
| 취소만 `CancelResult` | null 칸은 없지만 타입과 저장 모양이 둘로 는다 |
| `AccountResult`에 칸 추가 | 개설·정지 결과에 늘 비어 있는 칸이 생긴다 |
| 멱등 기록에 거래번호 칼럼 추가 | 예전 기록은 여전히 비어 있고 마이그레이션과 권한 부여가 는다 |
| 저장 형식에 버전 칸(`"v":2`) | 처음 구현. 형식이 쌓일 것처럼 보이고 지울 시점이 없어 뺐다(사용자 지적) |
| 기존 멱등 기록 삭제 마이그레이션 | 배포 직전 요청의 재시도가 다시 처리돼 돈이 두 번 움직인다 |

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/AccountApi.java b/hyunsu/src/main/java/com/pocketbank/account/AccountApi.java
index bd6652a..d0c1a10 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/AccountApi.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/AccountApi.java
@@ -25,15 +25,15 @@ public class AccountApi {
     }
 
     // 돈이 움직이는 거래는 멱등키가 있어야만 부를 수 있다(레슨 9 사용자 결정). 같은 키로 다시 오면 첫 결과를 돌려준다
-    public AccountResult deposit(IdempotencyKey key, String accountNumber, BigDecimal amount) {
+    public TransactionResult deposit(IdempotencyKey key, String accountNumber, BigDecimal amount) {
         return accountService.deposit(key, accountNumber, amount);
     }
 
-    public AccountResult withdraw(IdempotencyKey key, String accountNumber, BigDecimal amount) {
+    public TransactionResult withdraw(IdempotencyKey key, String accountNumber, BigDecimal amount) {
         return accountService.withdraw(key, accountNumber, amount);
     }
 
-    public AccountResult transfer(
+    public TransactionResult transfer(
             IdempotencyKey key, String fromAccountNumber, String toAccountNumber, BigDecimal amount) {
         return accountService.transfer(key, fromAccountNumber, toAccountNumber, amount);
     }
@@ -50,7 +50,7 @@ public class AccountApi {
         return accountService.close(accountNumber);
     }
 
-    public AccountResult cancel(IdempotencyKey key, String accountNumber, UUID transactionNumber) {
+    public TransactionResult cancel(IdempotencyKey key, String accountNumber, UUID transactionNumber) {
         return accountService.cancel(key, accountNumber, transactionNumber);
     }
 
diff --git a/hyunsu/src/main/java/com/pocketbank/account/TransactionResult.java b/hyunsu/src/main/java/com/pocketbank/account/TransactionResult.java
new file mode 100644
index 0000000..5c3c1da
--- /dev/null
+++ b/hyunsu/src/main/java/com/pocketbank/account/TransactionResult.java
@@ -0,0 +1,17 @@
+package com.pocketbank.account;
+
+import java.time.Instant;
+import java.util.Objects;
+import java.util.UUID;
+
+// 돈이 움직인 거래 하나의 결과. 계좌 상태(account)는 이 거래가 끝난 뒤의 값이다
+// transactionId: 이번 거래의 전표 번호. 취소면 새로 남긴 역분개 전표의 번호다. 같은 멱등키로 다시 오면 처음 번호 그대로다
+// originalTransactionId: 취소한 원거래 번호. 취소가 아니면 null
+// transactionId·postedAt 은 null 일 수 있다(예전 멱등 기록, IdempotencyStore)
+public record TransactionResult(
+        UUID transactionId, UUID originalTransactionId, Instant postedAt, AccountResult account) {
+
+    public TransactionResult {
+        Objects.requireNonNull(account, "account");
+    }
+}
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
index 22b26c4..c4f5f26 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
@@ -2,6 +2,7 @@ package com.pocketbank.account.domain;
 
 import com.pocketbank.account.AccountResult;
 import com.pocketbank.account.IdempotencyKey;
+import com.pocketbank.account.TransactionResult;
 import com.pocketbank.account.domain.IdempotencyStore.Scope;
 import com.pocketbank.account.domain.JournalEntryEntity.EntryType;
 import com.pocketbank.account.domain.JournalLineEntity.LedgerAccount;
@@ -49,7 +50,7 @@ public class AccountService {
     // 키 선점·처리·결과 저장이 한 트랜잭션이다. 업무 오류면 함께 롤백돼 같은 키로 다시 오면 새로 처리한다
     // 잠금 순서: 멱등 키(선점) → 계좌. 같은 키의 뒤 요청은 선점에서 기다려 계좌 락까지 가지 않는다
     @Transactional
-    public AccountResult deposit(IdempotencyKey key, String accountNumber, BigDecimal amount) {
+    public TransactionResult deposit(IdempotencyKey key, String accountNumber, BigDecimal amount) {
         return once(
                 Scope.DEPOSIT,
                 key,
@@ -58,7 +59,7 @@ public class AccountService {
     }
 
     @Transactional
-    public AccountResult withdraw(IdempotencyKey key, String accountNumber, BigDecimal amount) {
+    public TransactionResult withdraw(IdempotencyKey key, String accountNumber, BigDecimal amount) {
         return once(
                 Scope.WITHDRAWAL,
                 key,
@@ -67,7 +68,7 @@ public class AccountService {
     }
 
     @Transactional
-    public AccountResult transfer(
+    public TransactionResult transfer(
             IdempotencyKey key, String fromAccountNumber, String toAccountNumber, BigDecimal amount) {
         return once(
                 Scope.TRANSFER,
@@ -77,7 +78,7 @@ public class AccountService {
     }
 
     @Transactional
-    public AccountResult cancel(IdempotencyKey key, String accountNumber, UUID transactionNumber) {
+    public TransactionResult cancel(IdempotencyKey key, String accountNumber, UUID transactionNumber) {
         return once(
                 Scope.CANCEL,
                 key,
@@ -87,12 +88,12 @@ public class AccountService {
 
     // perform… 은 위 키 있는 메서드의 트랜잭션 안에서만 불린다. 같은 클래스 안에서 부르면 프록시를 거치지 않아,
     // 거기에 @Transactional 속성(readOnly 등)을 붙여도 조용히 무시된다
-    private AccountResult once(Scope scope, IdempotencyKey key, Record request, Supplier<AccountResult> work) {
-        Optional<AccountResult> replay = idempotencyStore.claim(scope, key.value(), request);
+    private TransactionResult once(Scope scope, IdempotencyKey key, Record request, Supplier<TransactionResult> work) {
+        Optional<TransactionResult> replay = idempotencyStore.claim(scope, key.value(), request);
         if (replay.isPresent()) {
             return replay.get();
         }
-        AccountResult result = work.get();
+        TransactionResult result = work.get();
         idempotencyStore.complete(scope, key.value(), result);
         return result;
     }
@@ -127,26 +128,28 @@ public class AccountService {
     // 트랜잭션이 없으면 조회가 끝난 계좌는 영속성 컨텍스트에서 떨어져 잔액 변경이 저장되지 않고, 이를 save 로 메우면
     // 그 save 가 따로 커밋돼 원장 저장이 실패해도 잔액만 늘어난다 (AccountServiceTest 가 두 경우 모두 확인)
     // 잠그고 읽는다. 락 없이 읽으면 동시 입금이 같은 잔액에 더해 한쪽 변경이 사라진다(AccountConcurrencyTest)
-    private AccountResult performDeposit(String accountNumber, BigDecimal amount) {
+    private TransactionResult performDeposit(String accountNumber, BigDecimal amount) {
         AccountEntity account = lockAccount(accountNumber);
         BigDecimal won = account.deposit(amount);
-        journalEntryRepository.save(JournalEntryEntity.deposit(account.getId(), won, Instant.now(clock)));
-        return toResult(account);
+        JournalEntryEntity entry =
+                journalEntryRepository.save(JournalEntryEntity.deposit(account.getId(), won, Instant.now(clock)));
+        return toTransactionResult(entry, null, account);
     }
 
     // 트랜잭션과 락이 필요한 이유는 performDeposit 과 같다
-    private AccountResult performWithdrawal(String accountNumber, BigDecimal amount) {
+    private TransactionResult performWithdrawal(String accountNumber, BigDecimal amount) {
         AccountEntity account = lockAccount(accountNumber);
         BigDecimal won = account.withdraw(amount);
-        journalEntryRepository.save(JournalEntryEntity.withdrawal(account.getId(), won, Instant.now(clock)));
-        return toResult(account);
+        JournalEntryEntity entry =
+                journalEntryRepository.save(JournalEntryEntity.withdrawal(account.getId(), won, Instant.now(clock)));
+        return toTransactionResult(entry, null, account);
     }
 
     // 두 계좌를 요청 방향이 아니라 계좌번호 순서로 잠근다. 요청 방향대로 잠그면 A→B 와 B→A 가 서로 상대가 쥔 락을
     // 기다려 데드락이 난다(재현 기록: docs/changes/06-transfer-2.md, 양방향 100건 중 82건 40P01)
     // 순서는 모든 거래가 같기만 하면 된다. 잠그기 전에는 id 를 모르니 유일한 계좌번호를 쓴다
     // 함정: 여러 계좌를 잠그는 곳은 모두 계좌번호 순서를 쓴다. id 순서는 계좌번호 순서와 다를 수 있어 섞으면 다시 데드락이 난다
-    private AccountResult performTransfer(String fromAccountNumber, String toAccountNumber, BigDecimal amount) {
+    private TransactionResult performTransfer(String fromAccountNumber, String toAccountNumber, BigDecimal amount) {
         if (fromAccountNumber.equals(toAccountNumber)) {
             throw new BusinessException(ErrorCode.SAME_ACCOUNT_TRANSFER);
         }
@@ -167,15 +170,16 @@ public class AccountService {
         // (재현 기록: docs/changes/08-account-status-5.md)
         dailyTransferLimit.check(sender.getId(), won, postedAt);
         receiver.deposit(won);
-        journalEntryRepository.save(JournalEntryEntity.transfer(sender.getId(), receiver.getId(), won, postedAt));
-        return toResult(sender);
+        JournalEntryEntity entry = journalEntryRepository.save(
+                JournalEntryEntity.transfer(sender.getId(), receiver.getId(), won, postedAt));
+        return toTransactionResult(entry, null, sender);
     }
 
     // 거래 취소(사용자 결정): 한국 날짜로 당일만, 전액. 이체는 보낸 계좌만 취소한다(받은 쪽이 되돌리면 남이 보낸 돈을 돌려보내는 일이 된다)
     // 잠금 순서: 원전표 → 관련 계좌(계좌번호 순서, transfer 와 같다). 이체 취소는 상대 계좌를 원전표에서 알아야 해 전표를 먼저 잠근다
     // 동시 취소는 원전표 잠금에서 줄을 서고, 뒤 요청은 REVERSED 를 읽어 거부된다. 전표를 잠그는 건 취소뿐이라 다른 거래와
     // 잠금 순서가 엇갈리지 않는다
-    private AccountResult performCancel(String accountNumber, UUID transactionNumber) {
+    private TransactionResult performCancel(String accountNumber, UUID transactionNumber) {
         JournalEntryEntity original = journalEntryRepository
                 .findForUpdateByPublicId(transactionNumber)
                 .orElseThrow(() -> new BusinessException(ErrorCode.TRANSACTION_NOT_FOUND));
@@ -210,8 +214,8 @@ public class AccountService {
                 accounts.get(entry.getKey()).deposit(entry.getValue().getAmount());
             }
         }
-        journalEntryRepository.save(original.reverse(postedAt));
-        return toResult(accounts.get(accountNumber));
+        JournalEntryEntity reversal = journalEntryRepository.save(original.reverse(postedAt));
+        return toTransactionResult(reversal, original.getPublicId(), accounts.get(accountNumber));
     }
 
     // 원장 줄에는 계좌 id 만 있어(JournalLineEntity) 잠글 순서를 정하려고 계좌번호만 따로 읽는다
@@ -281,6 +285,12 @@ public class AccountService {
     }
 
     // 엔티티 getter 가 이 패키지 안에서만 보이므로 결과 객체로의 변환은 여기서 한다
+    private static TransactionResult toTransactionResult(
+            JournalEntryEntity entry, UUID originalTransactionId, AccountEntity account) {
+        return new TransactionResult(
+                entry.getPublicId(), originalTransactionId, entry.getPostedAt(), toResult(account));
+    }
+
     private static AccountResult toResult(AccountEntity account) {
         return new AccountResult(
                 account.getAccountNumber(),
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/IdempotencyStore.java b/hyunsu/src/main/java/com/pocketbank/account/domain/IdempotencyStore.java
index 8b4902f..2c813da 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/IdempotencyStore.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/IdempotencyStore.java
@@ -1,6 +1,7 @@
 package com.pocketbank.account.domain;
 
 import com.pocketbank.account.AccountResult;
+import com.pocketbank.account.TransactionResult;
 import com.pocketbank.shared.BusinessException;
 import com.pocketbank.shared.ErrorCode;
 import java.nio.charset.StandardCharsets;
@@ -10,9 +11,13 @@ import java.sql.Timestamp;
 import java.time.Clock;
 import java.time.Instant;
 import java.util.HexFormat;
+import java.util.List;
 import java.util.Optional;
+import org.slf4j.Logger;
+import org.slf4j.LoggerFactory;
 import org.springframework.jdbc.core.simple.JdbcClient;
 import org.springframework.stereotype.Component;
+import tools.jackson.databind.JsonNode;
 import tools.jackson.databind.json.JsonMapper;
 
 // 멱등 기록(V13). 돈을 움직이는 서비스가 같은 트랜잭션 안에서 맨 먼저 claim, 처리 뒤 complete 를 부른다(레슨 9 사용자 결정)
@@ -21,9 +26,21 @@ import tools.jackson.databind.json.JsonMapper;
 @Component
 class IdempotencyStore {
 
+    private static final Logger log = LoggerFactory.getLogger(IdempotencyStore.class);
+
     private static final HexFormat HEX = HexFormat.of();
 
+    private static final List<String> CURRENT_FIELDS = List.of("transactionId", "postedAt", "account");
+    private static final List<String> ACCOUNT_FIELDS =
+            List.of("accountNumber", "ownerName", "balance", "status", "openedAt");
+    // 거래번호가 생기기 전 결과(AccountResult)의 칸. 그때 저장한 모양 그대로라 AccountResult 가 바뀌어도 고치지 않는다
+    private static final List<String> LEGACY_FIELDS =
+            List.of("accountNumber", "ownerName", "balance", "status", "openedAt");
+
     // 결과 JSON 형식을 웹 응답 설정과 떼어 놓는다. 웹 JSON 설정이 바뀌어도 저장된 기록을 계속 읽을 수 있어야 한다
+    // 함정: 결과는 TransactionResult 를 그대로 저장한다. TransactionResult·AccountResult 필드를 바꾸면 저장 형식도 바뀌고,
+    // 이 mapper 는 모르는 필드를 무시해 이름을 바꾸면 이미 저장된 기록의 그 값이 조용히 null 로 읽힌다.
+    // 바꿀 때는 보존 기간 동안 예전 모양도 읽게 두고(readResult), 기간이 지나면 그 분기를 지운다
     private static final JsonMapper JSON = JsonMapper.builder().build();
 
     private final JdbcClient jdbcClient;
@@ -38,7 +55,7 @@ class IdempotencyStore {
     // 같은 키를 다른 트랜잭션이 선점 중이면 PostgreSQL 이 INSERT 를 그 트랜잭션이 끝날 때까지 기다리게 한다(lock_timeout 3초 적용).
     // 그쪽이 커밋했으면 충돌로 0행, 롤백했으면(업무 오류) 이쪽이 선점한다(확인: IdempotencyStoreConcurrencyTest)
     // request: 요청 내용(계좌번호·금액 등)을 담은 작업별 record. 같은 키에 내용이 다르면 거부한다
-    Optional<AccountResult> claim(Scope scope, String key, Record request) {
+    Optional<TransactionResult> claim(Scope scope, String key, Record request) {
         String requestHash = hash(request);
         int inserted = jdbcClient
                 .sql("INSERT INTO idempotency_records (scope, idempotency_key, request_hash, created_at)"
@@ -65,11 +82,12 @@ class IdempotencyStore {
         if (stored.result() == null) {
             throw new IllegalStateException("idempotency record committed without result: " + scope);
         }
-        return Optional.of(JSON.readValue(stored.result(), AccountResult.class));
+        return Optional.of(readResult(scope, stored.result()));
     }
 
     // 비어 있는 행만 채운다. UPDATE(result) 권한만으로는 이미 채운 결과를 덮어쓰는 걸 막지 못한다
-    void complete(Scope scope, String key, AccountResult result) {
+    void complete(Scope scope, String key, TransactionResult result) {
+        requireComplete(scope, result);
         int updated = jdbcClient
                 .sql("UPDATE idempotency_records SET result = CAST(:result AS JSONB)"
                         + " WHERE scope = :scope AND idempotency_key = :key AND result IS NULL")
@@ -95,6 +113,45 @@ class IdempotencyStore {
         }
     }
 
+    // 거래번호가 생기기 전에는 계좌 결과(AccountResult)만 저장했다(account 칸 없이 계좌 칸이 맨 위에 있다). 이런 기록은
+    // 거래번호를 믿을 만하게 찾을 방법이 없어, 같은 키로 다시 온 요청이 500 이 되지 않게 계좌 결과만 돌려주고 거래번호는 비운다
+    // 원장과 기존 기록은 고치지 않는다. 이 분기는 멱등 기록 보존 기간과 만료된 키의 처리 정책이 정해진 뒤에 지운다
+    private static TransactionResult readResult(Scope scope, String json) {
+        JsonNode node = JSON.readTree(json);
+        // 두 모양 모두 필수 칸을 하나씩 확인한다. 한 칸만 보면 망가진 기록이 다른 모양으로 읽히고, 모르는 필드를 무시하는
+        // mapper 가 빈 값을 채워 조용히 응답한다. 값은 트리가 아니라 원문에서 읽는다(트리는 소수를 double 로 만든다)
+        if (node.isObject() && node.path("account").isObject()) {
+            requireValues(scope, node, CURRENT_FIELDS);
+            requireValues(scope, node.path("account"), ACCOUNT_FIELDS);
+            TransactionResult result = JSON.readValue(json, TransactionResult.class);
+            requireComplete(scope, result);
+            return result;
+        }
+        if (node.isObject() && !node.has("account")) {
+            requireValues(scope, node, LEGACY_FIELDS);
+            log.warn("replayed idempotency result stored before transaction ids scope={}", scope);
+            return new TransactionResult(null, null, null, JSON.readValue(json, AccountResult.class));
+        }
+        throw new IllegalStateException("unknown idempotency result shape: " + scope);
+    }
+
+    // 거래 결과에는 이번 거래번호·거래 시각이 있어야 하고, 취소면 원거래 번호도 있어야 한다. 빠진 채 저장하거나 돌려주면
+    // 재요청한 클라이언트가 거래를 확인할 수 없다
+    private static void requireComplete(Scope scope, TransactionResult result) {
+        boolean missingOriginal = scope == Scope.CANCEL && result.originalTransactionId() == null;
+        if (result.transactionId() == null || result.postedAt() == null || missingOriginal) {
+            throw new IllegalStateException("incomplete transaction result: " + scope);
+        }
+    }
+
+    private static void requireValues(Scope scope, JsonNode node, List<String> fields) {
+        for (String field : fields) {
+            if (node.path(field).isMissingNode() || node.path(field).isNull()) {
+                throw new IllegalStateException("idempotency result missing " + field + ": " + scope);
+            }
+        }
+    }
+
     private record Stored(String requestHash, String result) {}
 
     // 키의 범위(V13 ck_idempotency_records_scope 와 같은 값). HTTP 의 "메서드 + 경로 템플릿"에 해당한다
diff --git a/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java b/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
index 2081666..fa5e286 100644
--- a/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
+++ b/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
@@ -61,8 +61,9 @@ class AccountController {
             @RequestHeader(IDEMPOTENCY_KEY) @Pattern(regexp = IDEMPOTENCY_KEY_FORMAT) String idempotencyKey,
             @PathVariable @ValidAccountNumber(payload = InvalidAccountNumber.class) String accountNumber,
             @Valid @RequestBody DepositRequest request) {
-        return ApiResponse.success(AccountResponse.from(
-                accountApi.deposit(new IdempotencyKey(idempotencyKey), accountNumber, request.amount())));
+        return ApiResponse.success(AccountResponse.from(accountApi
+                .deposit(new IdempotencyKey(idempotencyKey), accountNumber, request.amount())
+                .account()));
     }
 
     // 인증이 없어 계좌번호만 알면 누구나 출금한다(레슨 22)
@@ -71,8 +72,9 @@ class AccountController {
             @RequestHeader(IDEMPOTENCY_KEY) @Pattern(regexp = IDEMPOTENCY_KEY_FORMAT) String idempotencyKey,
             @PathVariable @ValidAccountNumber(payload = InvalidAccountNumber.class) String accountNumber,
             @Valid @RequestBody WithdrawalRequest request) {
-        return ApiResponse.success(AccountResponse.from(
-                accountApi.withdraw(new IdempotencyKey(idempotencyKey), accountNumber, request.amount())));
+        return ApiResponse.success(AccountResponse.from(accountApi
+                .withdraw(new IdempotencyKey(idempotencyKey), accountNumber, request.amount())
+                .account()));
     }
 
     // 응답은 보내는 계좌의 결과다. 받는 사람의 이름·잔액은 보내는 사람에게 보여 줄 정보가 아니다
@@ -82,8 +84,10 @@ class AccountController {
             @RequestHeader(IDEMPOTENCY_KEY) @Pattern(regexp = IDEMPOTENCY_KEY_FORMAT) String idempotencyKey,
             @PathVariable @ValidAccountNumber(payload = InvalidAccountNumber.class) String accountNumber,
             @Valid @RequestBody TransferRequest request) {
-        return ApiResponse.success(AccountResponse.from(accountApi.transfer(
-                new IdempotencyKey(idempotencyKey), accountNumber, request.toAccountNumber(), request.amount())));
+        return ApiResponse.success(AccountResponse.from(accountApi
+                .transfer(
+                        new IdempotencyKey(idempotencyKey), accountNumber, request.toAccountNumber(), request.amount())
+                .account()));
     }
 
     // 상태 변경은 동작마다 경로를 둔다. 전이마다 규칙이 달라(해지는 잔액 0원) PATCH {status} 로 값만 바꾸는 모양이 맞지 않고,
@@ -116,8 +120,9 @@ class AccountController {
             @RequestHeader(IDEMPOTENCY_KEY) @Pattern(regexp = IDEMPOTENCY_KEY_FORMAT) String idempotencyKey,
             @PathVariable @ValidAccountNumber(payload = InvalidAccountNumber.class) String accountNumber,
             @PathVariable UUID transactionId) {
-        return ApiResponse.success(AccountResponse.from(
-                accountApi.cancel(new IdempotencyKey(idempotencyKey), accountNumber, transactionId)));
+        return ApiResponse.success(AccountResponse.from(accountApi
+                .cancel(new IdempotencyKey(idempotencyKey), accountNumber, transactionId)
+                .account()));
     }
 
     // 커서가 없으면 최근 거래부터. 다음 쪽은 응답의 nextCursor 를 그대로 보낸다
```

`TransactionResult.java`(새 파일)는 위 diff에 있다.

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `AccountServiceTest` | 입금·출금·이체 결과의 `transactionId`가 방금 남긴 전표 번호이고, 원거래 번호는 null이며, 거래 시각이 있다. 잔액은 `result.account()`에서 읽는다 |
| `AccountCancelTest` | 취소 결과의 `originalTransactionId`가 원거래 번호이고, `transactionId`는 역분개 전표 번호(원거래와 다름)다 |
| `AccountIdempotencyTest` | 같은 키로 다시 보낸 입금은 첫 거래번호를 그대로 받는다. 취소 재요청도 원거래 번호가 같다 |
| `IdempotencyStoreTest` | 저장된 결과에 거래번호가 있다. 예전 기록(AccountResult JSON)을 넣고 꺼내면 계좌 결과만 있고 거래번호는 null이다. 취소 결과는 원거래 번호까지 그대로 돌아온다. 배열, 문자열, 모르는 객체, 계좌가 null인 새 모양, 칸이 빠진 예전 모양, 거래 시각이나 계좌 잔액이 빠진 새 모양, 원거래 번호가 빠진 취소 기록은 서버 오류다. 거래번호·거래 시각이 없거나 원거래 번호 없는 취소 결과는 저장하지 않는다. `TransactionResult`는 계좌 없이 만들 수 없다 |
| `AccountConcurrencyTest`, `AccountApiTest`, `IdempotencyStoreConcurrencyTest` | 반환 타입을 맞췄다 |

## 검증

- **재현 → 수정:** 테스트를 먼저 바꾸자 `TransactionResult`가 없어 컴파일에 실패했다. 구현하자 통과했다.
- **`./gradlew check`:** 종료 코드 0. 필수 칸 검증(계좌 안 칸 포함)까지 넣은 뒤 `test` 481개 통과(Sentry 축소 A·B가 함께 반영된 작업 트리). 한 번은 검사 중 PC가 잠들어 36분이 걸렸고(두 테스트가 각 16분), 다시 돌리자 41초에 통과했다.

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음 | — |
| SHOULD IMPROVE | 버전을 매핑한 뒤에 본다 | 버전 칸을 없애 해당 없음 |
| SHOULD IMPROVE | 저장 형식이 공개 타입을 그대로 품는 함정이 코드에 드러나지 않는다 | `IdempotencyStore`의 mapper 주석에 적었다 |
| SHOULD IMPROVE | 예전 기록일 때 null이 되는 이유가 두 곳에 있다 | 이유는 `IdempotencyStore`에만, `TransactionResult`에는 null일 수 있다는 계약만 |
| MUST FIX | (필수 칸 검증 뒤 검증) 새 모양에서 `account` 안의 칸을 검사하지 않아 `"account":{}`가 빈 계좌 결과로 응답된다 | 계좌 칸 목록을 따로 두고 검사한다. 테스트 추가 |
| ALTERNATIVE | 취소가 아닌 거래에 원거래 번호가 있으면 거부하기 / `hasNonNull` 한 줄로 쓰기 | 채우는 곳이 `toTransactionResult` 한 곳이라 넣지 않았다 |
| ALTERNATIVE | 원거래 번호를 요청 파라미터 대신 전표에서 꺼내기 | 반영(`original.getPublicId()`, 값은 같고 출처가 드러난다) |
| ALTERNATIVE | 저장 전용 record로 공개 타입과 저장 형식 떼기 / `@JsonTypeInfo` 다형 역직렬화 | 지금 규모에서는 주석과 직접 분기로 충분하다 |
| DEFER | ①-b에서 예전 기록을 다시 꺼낸 HTTP 응답은 `transactionId`가 null이다. API 문서와 테스트에 적는다 | ①-b 보고서(`10-review-fixes-2.md`)에 적었다 |
| DEFER | 예전 형식 분기와 WARN은 멱등 기록 보존 기간이 지나면 지운다 | 보존 정책(기존 로드맵) |
| DEFER→반영 | 결과가 JSON 객체가 아니면(JSON `null`) 컨트롤러에서 NPE가 날 수 있다 | 객체가 아니면 바로 `IllegalStateException` |
| SHOULD IMPROVE | (버전 칸 제거 뒤 검증) 예전 모양 판별이 "`account`가 없음"뿐이라 새 기록이 잘못 들어갈 수 있다 / 새 모양을 읽은 뒤 검사가 없다 / 오류 경로 테스트가 없다 | 두 모양 모두 필수 칸을 확인한다(새 모양은 계좌 안의 칸까지). 테스트를 추가했다 |
| DEFER | 예전 레슨의 주석(`(레슨 9 사용자 결정)`, 재현 문서 경로 등 `AccountService`·`AccountApi`·`AccountController`·`IdempotencyStore`의 십여 곳) | 레슨 11 전 보완 ④ |
| KEEP | 거래번호·거래 시각의 출처, 취소·이체의 결과 계좌, 재요청 equals, 요청 해시 유지, WARN 내용, 트랜잭션 경계 | — |

## 바뀐 파일

```
 M ROADMAP.md
 M build.gradle.kts
 M src/main/java/com/pocketbank/account/AccountApi.java
 M src/main/java/com/pocketbank/account/domain/AccountService.java
 M src/main/java/com/pocketbank/account/domain/IdempotencyStore.java
 M src/main/java/com/pocketbank/channel/api/AccountController.java
 M src/main/java/com/pocketbank/shared/SentryEventScrubber.java
 M src/test/java/com/pocketbank/account/AccountApiTest.java
 M src/test/java/com/pocketbank/account/domain/AccountCancelTest.java
 M src/test/java/com/pocketbank/account/domain/AccountConcurrencyTest.java
 M src/test/java/com/pocketbank/account/domain/AccountIdempotencyTest.java
 M src/test/java/com/pocketbank/account/domain/AccountServiceTest.java
 M src/test/java/com/pocketbank/account/domain/IdempotencyStoreConcurrencyTest.java
 M src/test/java/com/pocketbank/account/domain/IdempotencyStoreTest.java
 M src/test/java/com/pocketbank/shared/ErrorReporterTest.java
 D src/test/java/com/pocketbank/shared/SentryDisabledTest.java
 M src/test/java/com/pocketbank/shared/SentryReportingTest.java
?? docs/changes/10-review-fixes-1.md
?? docs/changes/10-sentry-review-2.md
?? src/main/java/com/pocketbank/account/TransactionResult.java
```

## 남은 작업

①-b HTTP 응답 계약: `data = {transactionId, postedAt, originalTransactionId, account: {...}}`. 같은 경로에서 모양을 바꾼다(호환 깨짐, 사용자 결정)

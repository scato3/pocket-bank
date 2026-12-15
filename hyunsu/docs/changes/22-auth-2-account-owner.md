# 레슨 22 · 사용자 인증 2단계 — 계좌 소유자 확인(내 계좌만)

- 상태: 커밋 전
- 범위: common-web(헤더 이름), account-service(주인 열·확인·목록), interbank-service(송금 건의 요청 고객), channel-service(토큰 → 내부 헤더, 목록 API), system-test, perf 시드, ROADMAP
- 다음: 없음. 사용자 결정으로 이 단계 뒤 프로젝트를 멈춘다(2026-12-15)

## 문제

22-1 로 로그인은 생겼지만 계좌에 주인이 없었다. 로그인만 하면 남의 계좌번호로 입금·출금·이체·취소·정지·해지·내역 조회·타행 송금을 할 수 있었다.

재현: `AccountOwnershipTest` — 고객 A 가 연 계좌에 고객 B 가 출금·이체·취소·보류·내역 조회 → 고치기 전 11개 모두 실패(B 의 요청이 그대로 처리됨) → 고친 뒤 404.

## 결정 (사용자)

| 항목 | 정한 것 | 다른 선택지 |
|---|---|---|
| 확인 위치 | **계정계가 `accounts.owner_id` 를 저장하고 확인.** 채널계는 검증한 토큰의 sub 를 `X-Customer-Id` 로 넘기고, 대외계는 그 값을 보류 요청까지 넘긴다 | 계정계·대외계도 JWT 를 직접 검증(가장 안전, 작업 2배) / 채널계가 먼저 주인을 묻고 막기(내부 API 직접 호출엔 무방비) |
| 남의 계좌 응답 | **404 `ACCOUNT_NOT_FOUND`**(없는 계좌와 같게) | 403(계좌가 있다는 걸 알려 줌) |
| 범위 | **주인 확인 + 내 계좌 목록**(`GET /api/accounts`), 주인을 알 수 없는 예전 계좌는 아무도 못 씀 | 확인만 |

구현에서 정한 것:

| 항목 | 정한 것 | 이유 |
|---|---|---|
| 확인 시점 | `AccountApi` 에서 멱등 선점·분산 락 **전에** | 남의 계좌 요청이 락·멱등 기록을 남기지 않는다. 선점 뒤에 보면 남이 키를 알아낼 때 첫 결과(잔액 포함)를 재생해 받아 간다 |
| 잠금 없이 확인 | 별도 읽기 트랜잭션의 `existsBy…` | 주인은 바뀌지 않는다(엔티티 `updatable = false`, 앱 계정에 `owner_id` UPDATE 권한 없음). 그래서 확인과 거래 사이에 주인이 바뀌는 경쟁이 없다 |
| 이체 | 보내는 계좌만 확인 | 받는 계좌는 누구 것이든 된다 |
| 보류 확정·해제·무효 | 주인을 보지 않음 | 복구 작업이 보류 번호로 부르는 내부 처리다. 묶기는 확인한다 |
| 멱등 해시 | 개설·타행 송금 요청 해시에 고객 id | 이 둘은 키 재생이 계좌번호 확인을 거치지 않는다(개설은 계좌번호가 없고, 타행 송금 상태는 대외계에 있다) |
| 고객 id 꺼내기 | `@AuthenticationPrincipal Jwt` + `UUID.fromString(sub)` | 표준 리소스 서버 방식. 커스텀 인자 해석기는 엔드포인트 12개에선 득이 작다 |

## 운영 코드 (git diff 그대로, 테스트 코드 제외)

### `common-web/src/main/java/com/pocketbank/shared/CustomerIdHeader.java` (새 파일)

**왜:** 내부 서비스에 "누가 요청했나"를 넘기는 헤더 이름. 세 서비스가 같은 상수를 쓴다.

```java
package com.pocketbank.shared;

// 요청한 고객 id(채널계 로그인 사용자 id) 헤더. 채널계가 검증한 access token 의 sub 로만 채운다
// 함정: 내부 서비스는 이 값을 믿는다(내부망 신뢰). 채널계가 고객이 보낸 같은 이름의 헤더를 넘기면 남의 계좌를 쓸 수 있다
public final class CustomerIdHeader {

    public static final String NAME = "X-Customer-Id";

    private CustomerIdHeader() {}
}
```

### `account-service/src/main/resources/db/migration/V33__account_owner.sql` (새 파일)

**왜:** 계좌 주인 열. NOT NULL 을 걸지 않은 이유는 주석과 아래 "검토 결과" 1번.

```sql
-- 계좌 주인(채널계 users.id). 다른 DB 라 외래 키는 없다
-- NOT NULL 을 걸지 않는다. 이 열이 생기기 전 계좌는 주인을 알 수 없어 NULL 로 남고, 그 계좌는 주인 확인에서 늘 404 다(이체는 받는다)
-- 함정: CHECK (owner_id IS NOT NULL) NOT VALID 도 안 된다. NOT VALID 는 기존 행 검사만 건너뛰고, 그 행을 UPDATE(잔액·보류)하면 다시 검사해 실패한다
-- 새 계좌의 주인은 AccountEntity 가 지킨다. 앱 계정에 UPDATE 를 주지 않아 주인이 바뀌지 않고, 잠금 밖에서 한 주인 확인이 거래 끝까지 맞다
ALTER TABLE accounts ADD COLUMN owner_id UUID;
```

### `account-service/src/main/resources/db/migration/V34__index_accounts_owner_id.sql` (새 파일)

**왜:** 내 계좌 목록 조회. CONCURRENTLY 라 만드는 동안 잔액 변경을 막지 않는다.

```sql
-- 내 계좌 목록. CONCURRENTLY 라 만드는 동안 계좌 쓰기(잔액 변경)를 막지 않는다
CREATE INDEX CONCURRENTLY ix_accounts_owner_id ON accounts (owner_id);
```

### `account-service/src/main/resources/db/migration/V34__index_accounts_owner_id.sql.conf` (새 파일)

**왜:** CONCURRENTLY 는 트랜잭션 안에서 못 돌린다(V31·V32 와 같다).

```
executeInTransaction=false
```

### `account-service/src/main/java/com/pocketbank/account/domain/AccountEntity.java`

**왜:** 개설할 때 주인을 받는다. updatable = false 와 앱 계정 권한(UPDATE 없음) 덕에 주인은 바뀌지 않는다.

```diff
diff --git a/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/AccountEntity.java b/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/AccountEntity.java
index 907cbba..4443e3c 100644
--- a/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/AccountEntity.java
+++ b/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/AccountEntity.java
@@ -14,6 +14,8 @@ import jakarta.persistence.Table;
 import java.math.BigDecimal;
 import java.time.Instant;
 import java.time.temporal.ChronoUnit;
+import java.util.Objects;
+import java.util.UUID;
 
 // 계좌 엔티티. setter 없이 open() 으로만 만들고 잔액·상태는 도메인 메서드로만 바꾼다
 @Entity
@@ -32,6 +34,9 @@ class AccountEntity {
     @Column(name = "account_number", nullable = false, updatable = false, length = ACCOUNT_NUMBER_MAX_LENGTH)
     private String accountNumber;
 
+    @Column(name = "owner_id", nullable = false, updatable = false)
+    private UUID ownerId;
+
     @Column(name = "owner_name", nullable = false, length = OWNER_NAME_MAX_LENGTH)
     private String ownerName;
 
@@ -51,9 +56,10 @@ class AccountEntity {
 
     protected AccountEntity() {}
 
-    static AccountEntity open(String accountNumber, String ownerName, Instant openedAt) {
+    static AccountEntity open(String accountNumber, UUID ownerId, String ownerName, Instant openedAt) {
         AccountEntity account = new AccountEntity();
         account.accountNumber = accountNumber;
+        account.ownerId = Objects.requireNonNull(ownerId);
         account.ownerName = normalizeOwnerName(ownerName);
         account.balance = BigDecimal.ZERO;
         account.heldAmount = BigDecimal.ZERO;
```

### `account-service/src/main/java/com/pocketbank/account/domain/AccountRepository.java`

**왜:** 주인 확인(exists — 엔티티를 영속성 컨텍스트에 올리지 않아 뒤의 잠금 조회 규칙을 깨지 않는다)과 목록.

```diff
diff --git a/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/AccountRepository.java b/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/AccountRepository.java
index b340aa9..00a2bfa 100644
--- a/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/AccountRepository.java
+++ b/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/AccountRepository.java
@@ -1,7 +1,9 @@
 package com.pocketbank.account.domain;
 
 import jakarta.persistence.LockModeType;
+import java.util.List;
 import java.util.Optional;
+import java.util.UUID;
 import org.springframework.data.jpa.repository.JpaRepository;
 import org.springframework.data.jpa.repository.Lock;
 import org.springframework.data.jpa.repository.Query;
@@ -10,6 +12,10 @@ interface AccountRepository extends JpaRepository<AccountEntity, Long> {
 
     Optional<AccountEntity> findByAccountNumber(String accountNumber);
 
+    boolean existsByAccountNumberAndOwnerId(String accountNumber, UUID ownerId);
+
+    List<AccountEntity> findByOwnerIdOrderById(UUID ownerId);
+
     // SELECT ... FOR NO KEY UPDATE 로 나간다. 원장 INSERT 의 외래 키 검사는 막지 않는다
     // 함정: 잔액을 바꾸는 트랜잭션의 첫 조회여야 한다. 먼저 락 없이 읽으면 영속성 컨텍스트가 그 오래된 엔티티를 돌려준다
     @Lock(LockModeType.PESSIMISTIC_WRITE)
```

### `account-service/src/main/java/com/pocketbank/account/domain/CustomerAccounts.java` (새 파일)

**왜:** 주인 확인을 한 곳에 둔다. 남의 계좌도 없는 계좌와 같은 404.

```java
package com.pocketbank.account.domain;

import com.pocketbank.account.AccountResult;
import com.pocketbank.shared.BusinessException;
import com.pocketbank.shared.ErrorCode;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

// 고객과 계좌 주인. 계좌번호로 들어오는 요청은 모두 거래 전에 주인을 확인한다
@Component
public class CustomerAccounts {

    private final AccountRepository accountRepository;

    CustomerAccounts(AccountRepository accountRepository) {
        this.accountRepository = accountRepository;
    }

    // 남의 계좌도 없는 계좌와 같은 404 다. 다르게 답하면 남의 계좌번호가 있는지 캐낼 수 있다
    // 잠그지 않고 확인해도 된다. 주인은 개설 뒤 바뀌지 않는다(엔티티 updatable = false, 앱 계정 UPDATE 권한 없음)
    @Transactional(readOnly = true)
    public void requireOwner(UUID customerId, String accountNumber) {
        if (!accountRepository.existsByAccountNumberAndOwnerId(accountNumber, customerId)) {
            throw new BusinessException(ErrorCode.ACCOUNT_NOT_FOUND);
        }
    }

    @Transactional(readOnly = true)
    public List<AccountResult> findAll(UUID customerId) {
        return accountRepository.findByOwnerIdOrderById(customerId).stream()
                .map(AccountService::toResult)
                .toList();
    }
}
```

### `account-service/src/main/java/com/pocketbank/account/domain/AccountService.java`

**왜:** 개설 멱등 해시에 고객 id. 빠지면 남이 같은 키로 남의 계좌번호를 받아 간다.

```diff
diff --git a/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/AccountService.java b/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/AccountService.java
index 81d8e8d..90b888c 100644
--- a/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/AccountService.java
+++ b/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/AccountService.java
@@ -100,7 +100,8 @@ public class AccountService {
     }
 
     // 멱등 기록의 요청 내용. 필드 이름·순서가 해시에 들어가 바꾸면 예전 기록과 다른 요청이 된다
-    private record OpenRequest(String ownerName) {}
+    // 고객 id 가 들어 있어 남이 같은 키를 보내면 다른 요청(409)이 된다. 빠지면 남의 개설 결과(계좌번호)를 돌려준다
+    private record OpenRequest(UUID customerId, String ownerName) {}
 
     private record MoneyRequest(String accountNumber, String amount) {}
 
@@ -112,8 +113,8 @@ public class AccountService {
     // 시퀀스 번호는 롤백돼도 되돌아가지 않아 계좌번호에 빈칸이 생길 수 있다. 정상이다
     // 같은 키로 다시 오면 계좌를 새로 만들지 않고 첫 결과를 돌려준다
     @Transactional
-    public AccountResult open(IdempotencyKey key, String ownerName) {
-        OpenRequest request = new OpenRequest(ownerName);
+    public AccountResult open(IdempotencyKey key, UUID customerId, String ownerName) {
+        OpenRequest request = new OpenRequest(customerId, ownerName);
         Optional<AccountResult> replay = idempotencyStore.claimOpen(key.value(), request);
         if (replay.isPresent()) {
             return replay.get();
@@ -121,7 +122,7 @@ public class AccountService {
         long sequence = accountRepository.nextAccountSequence();
         String accountNumber = AccountNumber.format(sequence);
         Instant now = Instant.now(clock);
-        AccountEntity account = AccountEntity.open(accountNumber, ownerName, now);
+        AccountEntity account = AccountEntity.open(accountNumber, customerId, ownerName, now);
         AccountResult result = toResult(accountRepository.save(account));
         idempotencyStore.completeOpen(key.value(), result);
         return result;
@@ -277,7 +278,7 @@ public class AccountService {
                 entry.getPublicId(), originalTransactionId, entry.getPostedAt(), toResult(account));
     }
 
-    private static AccountResult toResult(AccountEntity account) {
+    static AccountResult toResult(AccountEntity account) {
         return new AccountResult(
                 account.getAccountNumber(),
                 account.getOwnerName(),
```

### `account-service/src/main/java/com/pocketbank/account/AccountApi.java`

**왜:** 계좌번호로 들어오는 모든 요청이 멱등 선점·잠금 전에 주인을 본다. 이체는 보내는 계좌만. 보류 확정·해제·무효는 복구 작업이 보류 번호로 부르는 처리라 보지 않는다.

```diff
diff --git a/hyunsu/account-service/src/main/java/com/pocketbank/account/AccountApi.java b/hyunsu/account-service/src/main/java/com/pocketbank/account/AccountApi.java
index ca137a7..78e4292 100644
--- a/hyunsu/account-service/src/main/java/com/pocketbank/account/AccountApi.java
+++ b/hyunsu/account-service/src/main/java/com/pocketbank/account/AccountApi.java
@@ -2,6 +2,7 @@ package com.pocketbank.account;
 
 import com.pocketbank.account.domain.AccountLocks;
 import com.pocketbank.account.domain.AccountService;
+import com.pocketbank.account.domain.CustomerAccounts;
 import com.pocketbank.account.domain.HoldService;
 import com.pocketbank.account.domain.TransactionHistoryQuery;
 import java.math.BigDecimal;
@@ -19,59 +20,77 @@ public class AccountApi {
     private final HoldService holdService;
     private final TransactionHistoryQuery transactionHistoryQuery;
     private final AccountLocks accountLocks;
+    private final CustomerAccounts customerAccounts;
 
     AccountApi(
             AccountService accountService,
             HoldService holdService,
             TransactionHistoryQuery transactionHistoryQuery,
-            AccountLocks accountLocks) {
+            AccountLocks accountLocks,
+            CustomerAccounts customerAccounts) {
         this.accountService = accountService;
         this.holdService = holdService;
         this.transactionHistoryQuery = transactionHistoryQuery;
         this.accountLocks = accountLocks;
+        this.customerAccounts = customerAccounts;
     }
 
     // 쓰기 요청(개설·돈이 움직이는 거래)은 멱등키가 있어야만 부를 수 있다. 같은 키로 다시 오면 첫 결과를 돌려준다
-    public AccountResult open(IdempotencyKey key, String ownerName) {
-        return accountService.open(key, ownerName);
+    public AccountResult open(IdempotencyKey key, UUID customerId, String ownerName) {
+        return accountService.open(key, customerId, ownerName);
     }
 
-    public TransactionResult deposit(IdempotencyKey key, String accountNumber, BigDecimal amount) {
+    public List<AccountResult> accounts(UUID customerId) {
+        return customerAccounts.findAll(customerId);
+    }
+
+    // 계좌번호로 들어오는 요청은 멱등 선점·잠금보다 먼저 주인을 본다. 남의 계좌 요청은 락도 멱등 기록도 남기지 않는다
+    // 함정: 멱등 재생(같은 키로 다시 온 요청)도 이 확인을 지난다. 선점 뒤에 보면 남이 키를 알아낼 때 첫 결과를 받아 간다
+    public TransactionResult deposit(UUID customerId, IdempotencyKey key, String accountNumber, BigDecimal amount) {
+        customerAccounts.requireOwner(customerId, accountNumber);
         return accountLocks.withAccounts(() -> accountService.deposit(key, accountNumber, amount), accountNumber);
     }
 
-    public TransactionResult withdraw(IdempotencyKey key, String accountNumber, BigDecimal amount) {
+    public TransactionResult withdraw(UUID customerId, IdempotencyKey key, String accountNumber, BigDecimal amount) {
+        customerAccounts.requireOwner(customerId, accountNumber);
         return accountLocks.withAccounts(() -> accountService.withdraw(key, accountNumber, amount), accountNumber);
     }
 
+    // 보내는 계좌만 내 것이어야 한다. 받는 계좌는 누구 것이든 된다
     public TransactionResult transfer(
-            IdempotencyKey key, String fromAccountNumber, String toAccountNumber, BigDecimal amount) {
+            UUID customerId, IdempotencyKey key, String fromAccountNumber, String toAccountNumber, BigDecimal amount) {
+        customerAccounts.requireOwner(customerId, fromAccountNumber);
         return accountLocks.withAccounts(
                 () -> accountService.transfer(key, fromAccountNumber, toAccountNumber, amount),
                 fromAccountNumber,
                 toAccountNumber);
     }
 
-    public AccountResult suspend(String accountNumber) {
+    public AccountResult suspend(UUID customerId, String accountNumber) {
+        customerAccounts.requireOwner(customerId, accountNumber);
         return accountService.suspend(accountNumber);
     }
 
-    public AccountResult reactivate(String accountNumber) {
+    public AccountResult reactivate(UUID customerId, String accountNumber) {
+        customerAccounts.requireOwner(customerId, accountNumber);
         return accountService.reactivate(accountNumber);
     }
 
-    public AccountResult close(String accountNumber) {
+    public AccountResult close(UUID customerId, String accountNumber) {
+        customerAccounts.requireOwner(customerId, accountNumber);
         return accountService.close(accountNumber);
     }
 
-    public TransactionResult cancel(IdempotencyKey key, String accountNumber, UUID transactionNumber) {
+    public TransactionResult cancel(UUID customerId, IdempotencyKey key, String accountNumber, UUID transactionNumber) {
+        customerAccounts.requireOwner(customerId, accountNumber);
         // 상대 계좌(이체 취소)는 원전표를 읽어야 알 수 있어 요청 계좌만 잡는다. 상대 계좌는 DB 락이 맡는다
         return accountLocks.withAccounts(
                 () -> accountService.cancel(key, accountNumber, transactionNumber), accountNumber);
     }
 
-    // 지급 보류(타행 송금 등). 보류 번호로 멱등하다
-    public HoldResult placeHold(UUID holdId, String accountNumber, BigDecimal amount) {
+    // 지급 보류(타행 송금 등). 보류 번호로 멱등하다. 확정·해제·무효는 복구 작업도 부르는 보류 번호 단위 처리라 주인을 보지 않는다
+    public HoldResult placeHold(UUID customerId, UUID holdId, String accountNumber, BigDecimal amount) {
+        customerAccounts.requireOwner(customerId, accountNumber);
         return accountLocks.withAccounts(() -> holdService.place(holdId, accountNumber, amount), accountNumber);
     }
 
@@ -91,7 +110,8 @@ public class AccountApi {
         return holdService.findHeldBefore(heldBefore);
     }
 
-    public TransactionPage transactions(String accountNumber, Long cursor, int size) {
+    public TransactionPage transactions(UUID customerId, String accountNumber, Long cursor, int size) {
+        customerAccounts.requireOwner(customerId, accountNumber);
         return transactionHistoryQuery.findPage(accountNumber, cursor, size);
     }
 }
```

### `account-service/src/main/java/com/pocketbank/account/api/AccountController.java`

**왜:** 내부 API 가 고객 id 헤더를 받고, 내 계좌 목록 GET /internal/accounts.

```diff
diff --git a/hyunsu/account-service/src/main/java/com/pocketbank/account/api/AccountController.java b/hyunsu/account-service/src/main/java/com/pocketbank/account/api/AccountController.java
index e41f4f2..7b15b6a 100644
--- a/hyunsu/account-service/src/main/java/com/pocketbank/account/api/AccountController.java
+++ b/hyunsu/account-service/src/main/java/com/pocketbank/account/api/AccountController.java
@@ -7,6 +7,7 @@ import com.pocketbank.account.IdempotencyKey;
 import com.pocketbank.account.TransactionPage;
 import com.pocketbank.account.TransactionResult;
 import com.pocketbank.shared.ApiResponse;
+import com.pocketbank.shared.CustomerIdHeader;
 import com.pocketbank.shared.IdempotencyKeyHeader;
 import com.pocketbank.shared.ValidAccountNumber;
 import jakarta.validation.Valid;
@@ -30,6 +31,7 @@ import org.springframework.web.bind.annotation.ResponseStatus;
 import org.springframework.web.bind.annotation.RestController;
 
 // 계정계 내부 API. 채널계만 부른다. 아직 서비스 간 인증이 없어 포트를 밖에 열지 않는다(알려진 보안 구멍)
+// 고객 id 헤더는 채널계가 토큰에서 꺼낸 값이다. 계좌 주인 확인은 AccountApi 가 한다
 // 채널계가 이미 검증하지만 여기서도 같은 규칙으로 거부한다. 멱등키가 컬럼 길이를 넘으면 DB 오류(500)가 난다
 @RestController
 @RequestMapping("/internal/accounts")
@@ -44,77 +46,104 @@ class AccountController {
     @PostMapping
     @ResponseStatus(HttpStatus.CREATED)
     ApiResponse<AccountResponse> open(
+            @RequestHeader(CustomerIdHeader.NAME) UUID customerId,
             @RequestHeader(IdempotencyKeyHeader.NAME) @Pattern(regexp = IdempotencyKeyHeader.FORMAT)
                     String idempotencyKey,
             @Valid @RequestBody OpenAccountRequest request) {
-        return ApiResponse.success(
-                AccountResponse.from(accountApi.open(new IdempotencyKey(idempotencyKey), request.ownerName())));
+        return ApiResponse.success(AccountResponse.from(
+                accountApi.open(new IdempotencyKey(idempotencyKey), customerId, request.ownerName())));
+    }
+
+    // 개설 순서
+    @GetMapping
+    ApiResponse<AccountsResponse> accounts(@RequestHeader(CustomerIdHeader.NAME) UUID customerId) {
+        return ApiResponse.success(new AccountsResponse(accountApi.accounts(customerId).stream()
+                .map(AccountResponse::from)
+                .toList()));
     }
 
     @PostMapping("/{accountNumber}/deposits")
     ApiResponse<TransactionResponse> deposit(
+            @RequestHeader(CustomerIdHeader.NAME) UUID customerId,
             @RequestHeader(IdempotencyKeyHeader.NAME) @Pattern(regexp = IdempotencyKeyHeader.FORMAT)
                     String idempotencyKey,
             @PathVariable @ValidAccountNumber String accountNumber,
             @Valid @RequestBody AmountRequest request) {
         return ApiResponse.success(TransactionResponse.from(
-                accountApi.deposit(new IdempotencyKey(idempotencyKey), accountNumber, request.amount())));
+                accountApi.deposit(customerId, new IdempotencyKey(idempotencyKey), accountNumber, request.amount())));
     }
 
     @PostMapping("/{accountNumber}/withdrawals")
     ApiResponse<TransactionResponse> withdraw(
+            @RequestHeader(CustomerIdHeader.NAME) UUID customerId,
             @RequestHeader(IdempotencyKeyHeader.NAME) @Pattern(regexp = IdempotencyKeyHeader.FORMAT)
                     String idempotencyKey,
             @PathVariable @ValidAccountNumber String accountNumber,
             @Valid @RequestBody AmountRequest request) {
         return ApiResponse.success(TransactionResponse.from(
-                accountApi.withdraw(new IdempotencyKey(idempotencyKey), accountNumber, request.amount())));
+                accountApi.withdraw(customerId, new IdempotencyKey(idempotencyKey), accountNumber, request.amount())));
     }
 
     @PostMapping("/{accountNumber}/transfers")
     ApiResponse<TransactionResponse> transfer(
+            @RequestHeader(CustomerIdHeader.NAME) UUID customerId,
             @RequestHeader(IdempotencyKeyHeader.NAME) @Pattern(regexp = IdempotencyKeyHeader.FORMAT)
                     String idempotencyKey,
             @PathVariable @ValidAccountNumber String accountNumber,
             @Valid @RequestBody TransferRequest request) {
         return ApiResponse.success(TransactionResponse.from(accountApi.transfer(
-                new IdempotencyKey(idempotencyKey), accountNumber, request.toAccountNumber(), request.amount())));
+                customerId,
+                new IdempotencyKey(idempotencyKey),
+                accountNumber,
+                request.toAccountNumber(),
+                request.amount())));
     }
 
     @PostMapping("/{accountNumber}/suspend")
-    ApiResponse<AccountResponse> suspend(@PathVariable @ValidAccountNumber String accountNumber) {
-        return ApiResponse.success(AccountResponse.from(accountApi.suspend(accountNumber)));
+    ApiResponse<AccountResponse> suspend(
+            @RequestHeader(CustomerIdHeader.NAME) UUID customerId,
+            @PathVariable @ValidAccountNumber String accountNumber) {
+        return ApiResponse.success(AccountResponse.from(accountApi.suspend(customerId, accountNumber)));
     }
 
     @PostMapping("/{accountNumber}/reactivate")
-    ApiResponse<AccountResponse> reactivate(@PathVariable @ValidAccountNumber String accountNumber) {
-        return ApiResponse.success(AccountResponse.from(accountApi.reactivate(accountNumber)));
+    ApiResponse<AccountResponse> reactivate(
+            @RequestHeader(CustomerIdHeader.NAME) UUID customerId,
+            @PathVariable @ValidAccountNumber String accountNumber) {
+        return ApiResponse.success(AccountResponse.from(accountApi.reactivate(customerId, accountNumber)));
     }
 
     @PostMapping("/{accountNumber}/close")
-    ApiResponse<AccountResponse> close(@PathVariable @ValidAccountNumber String accountNumber) {
-        return ApiResponse.success(AccountResponse.from(accountApi.close(accountNumber)));
+    ApiResponse<AccountResponse> close(
+            @RequestHeader(CustomerIdHeader.NAME) UUID customerId,
+            @PathVariable @ValidAccountNumber String accountNumber) {
+        return ApiResponse.success(AccountResponse.from(accountApi.close(customerId, accountNumber)));
     }
 
     @PostMapping("/{accountNumber}/transactions/{transactionId}/cancel")
     ApiResponse<TransactionResponse> cancel(
+            @RequestHeader(CustomerIdHeader.NAME) UUID customerId,
             @RequestHeader(IdempotencyKeyHeader.NAME) @Pattern(regexp = IdempotencyKeyHeader.FORMAT)
                     String idempotencyKey,
             @PathVariable @ValidAccountNumber String accountNumber,
             @PathVariable UUID transactionId) {
         return ApiResponse.success(TransactionResponse.from(
-                accountApi.cancel(new IdempotencyKey(idempotencyKey), accountNumber, transactionId)));
+                accountApi.cancel(customerId, new IdempotencyKey(idempotencyKey), accountNumber, transactionId)));
     }
 
     // 커서는 원장 줄 id(내부 id) 그대로다. 밖에 내보낼 때는 채널계가 암호화한다
     @GetMapping("/{accountNumber}/transactions")
     ApiResponse<TransactionsResponse> transactions(
+            @RequestHeader(CustomerIdHeader.NAME) UUID customerId,
             @PathVariable @ValidAccountNumber String accountNumber,
             @RequestParam(required = false) Long cursor,
             @RequestParam(defaultValue = "20") @Min(1) @Max(TransactionPage.MAX_SIZE) int size) {
-        return ApiResponse.success(TransactionsResponse.from(accountApi.transactions(accountNumber, cursor, size)));
+        return ApiResponse.success(
+                TransactionsResponse.from(accountApi.transactions(customerId, accountNumber, cursor, size)));
     }
 
+    record AccountsResponse(List<AccountResponse> accounts) {}
+
     // 빠진 값만 여기서 거부한다. 나머지 이름 규칙은 AccountEntity 한 곳에 있다
     record OpenAccountRequest(@NotNull String ownerName) {}
```

### `account-service/src/main/java/com/pocketbank/account/api/HoldController.java`

**왜:** 보류 묶기에 고객 id 헤더. 대외계가 넘긴다.

```diff
diff --git a/hyunsu/account-service/src/main/java/com/pocketbank/account/api/HoldController.java b/hyunsu/account-service/src/main/java/com/pocketbank/account/api/HoldController.java
index cd95307..8564c8a 100644
--- a/hyunsu/account-service/src/main/java/com/pocketbank/account/api/HoldController.java
+++ b/hyunsu/account-service/src/main/java/com/pocketbank/account/api/HoldController.java
@@ -4,6 +4,7 @@ import com.pocketbank.account.AccountApi;
 import com.pocketbank.account.HoldResult;
 import com.pocketbank.account.HoldStatus;
 import com.pocketbank.shared.ApiResponse;
+import com.pocketbank.shared.CustomerIdHeader;
 import com.pocketbank.shared.ValidAccountNumber;
 import jakarta.validation.Valid;
 import jakarta.validation.constraints.NotNull;
@@ -16,6 +17,7 @@ import org.springframework.web.bind.annotation.PathVariable;
 import org.springframework.web.bind.annotation.PostMapping;
 import org.springframework.web.bind.annotation.PutMapping;
 import org.springframework.web.bind.annotation.RequestBody;
+import org.springframework.web.bind.annotation.RequestHeader;
 import org.springframework.web.bind.annotation.RequestMapping;
 import org.springframework.web.bind.annotation.RequestParam;
 import org.springframework.web.bind.annotation.RestController;
@@ -33,9 +35,12 @@ class HoldController {
     }
 
     @PutMapping("/{holdId}")
-    ApiResponse<HoldResponse> place(@PathVariable UUID holdId, @Valid @RequestBody PlaceHoldRequest request) {
+    ApiResponse<HoldResponse> place(
+            @RequestHeader(CustomerIdHeader.NAME) UUID customerId,
+            @PathVariable UUID holdId,
+            @Valid @RequestBody PlaceHoldRequest request) {
         return ApiResponse.success(
-                HoldResponse.from(accountApi.placeHold(holdId, request.accountNumber(), request.amount())));
+                HoldResponse.from(accountApi.placeHold(customerId, holdId, request.accountNumber(), request.amount())));
     }
 
     @PostMapping("/{holdId}/settle")
```

### `interbank-service/src/main/resources/db/migration/V6__interbank_transfer_customer.sql` (새 파일)

**왜:** 송금 건에 요청 고객. 상태 조회·같은 키 재요청을 그 고객만 받게.

```sql
-- 송금을 요청한 고객(채널계 users.id). 상태 조회·같은 멱등키 재요청은 이 고객만 받는다
-- NOT NULL 을 걸지 않는다. 이 열이 생기기 전 송금 건은 NULL 로 남아 고객에게 보이지 않고, 복구 작업은 상태를 바꿔 닫는다
-- (CHECK … NOT VALID 는 그 상태 UPDATE 를 막는다)
ALTER TABLE interbank_transfers ADD COLUMN customer_id UUID;
```

### `interbank-service/src/main/java/com/pocketbank/transfer/InterbankTransferEntity.java`

**왜:** 고객 id 읽기.

```diff
diff --git a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/InterbankTransferEntity.java b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/InterbankTransferEntity.java
index d92142d..51ea2dd 100644
--- a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/InterbankTransferEntity.java
+++ b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/InterbankTransferEntity.java
@@ -35,6 +35,9 @@ class InterbankTransferEntity {
     @Column(name = "request_hash", nullable = false, updatable = false, length = 64)
     private String requestHash;
 
+    @Column(name = "customer_id", updatable = false)
+    private UUID customerId;
+
     @Column(name = "from_account_number", nullable = false, updatable = false, length = 20)
     private String fromAccountNumber;
 
@@ -103,6 +106,10 @@ class InterbankTransferEntity {
         return new InterbankTransferResult(publicId, status, amount, requestedAt);
     }
 
+    UUID getCustomerId() {
+        return customerId;
+    }
+
     UUID getPublicId() {
         return publicId;
     }
```

### `interbank-service/src/main/java/com/pocketbank/transfer/InterbankTransferStore.java`

**왜:** 요청 해시에 고객 id, 조회는 고객 id 까지 맞아야 보여 준다.

```diff
diff --git a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/InterbankTransferStore.java b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/InterbankTransferStore.java
index 4969dbe..18f8783 100644
--- a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/InterbankTransferStore.java
+++ b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/InterbankTransferStore.java
@@ -52,7 +52,9 @@ class InterbankTransferStore {
     record Claim(InterbankTransferResult transfer, boolean created) {}
 
     // 멱등 기록의 요청 내용. 필드 이름·순서가 해시에 들어가 바꾸면 예전 기록과 다른 요청이 된다
-    private record Request(String fromAccountNumber, String toBankCode, String toAccountNumber, String amount) {}
+    // 고객 id 가 들어 있어 남이 같은 키를 보내면 다른 요청(422)이 된다. 빠지면 남의 송금 상태를 돌려준다
+    private record Request(
+            UUID customerId, String fromAccountNumber, String toBankCode, String toAccountNumber, String amount) {}
 
     // 처음 보는 키면 송금 건(REQUESTED)을 만들고, 이미 있으면 그 송금 건을 돌려준다. 같은 키에 다른 내용이면 거부한다
     // 같은 키가 동시에 오면 INSERT 가 앞의 선점 트랜잭션이 끝날 때까지만 기다린다(보류·송금까지 기다리지 않는다)
@@ -60,22 +62,25 @@ class InterbankTransferStore {
     @Transactional
     Claim claim(
             String idempotencyKey,
+            UUID customerId,
             String fromAccountNumber,
             String toBankCode,
             String toAccountNumber,
             BigDecimal amount) {
-        String requestHash = hash(new Request(fromAccountNumber, toBankCode, toAccountNumber, normalize(amount)));
+        String requestHash =
+                hash(new Request(customerId, fromAccountNumber, toBankCode, toAccountNumber, normalize(amount)));
         for (int attempt = 0; attempt < 2; attempt++) {
             UUID publicId = UUID.randomUUID();
             Instant requestedAt = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
             int inserted = jdbcClient
-                    .sql("INSERT INTO interbank_transfers (public_id, idempotency_key, request_hash,"
+                    .sql("INSERT INTO interbank_transfers (public_id, idempotency_key, request_hash, customer_id,"
                             + " from_account_number, to_bank_code, to_account_number, status, requested_at)"
-                            + " VALUES (:publicId, :key, :hash, :from, :bank, :to, 'REQUESTED', :requestedAt)"
+                            + " VALUES (:publicId, :key, :hash, :customerId, :from, :bank, :to, 'REQUESTED', :requestedAt)"
                             + " ON CONFLICT (idempotency_key) DO NOTHING")
                     .param("publicId", publicId)
                     .param("key", idempotencyKey)
                     .param("hash", requestHash)
+                    .param("customerId", customerId)
                     .param("from", fromAccountNumber)
                     .param("bank", toBankCode)
                     .param("to", toAccountNumber)
@@ -164,11 +169,12 @@ class InterbankTransferStore {
         return publicIds.stream().filter(id -> !open.contains(id)).toList();
     }
 
-    // 보내는 계좌의 송금만 보여 준다. 다른 계좌의 송금 번호면 없는 것처럼 답한다
+    // 요청한 고객의, 보내는 계좌의 송금만 보여 준다. 아니면 없는 것처럼 답한다
     @Transactional(readOnly = true)
-    InterbankTransferResult find(String accountNumber, UUID publicId) {
+    InterbankTransferResult find(UUID customerId, String accountNumber, UUID publicId) {
         return repository
                 .findByPublicId(publicId)
+                .filter(t -> customerId.equals(t.getCustomerId()))
                 .filter(t -> t.getFromAccountNumber().equals(accountNumber))
                 .map(InterbankTransferEntity::toResult)
                 .orElseThrow(() -> new BusinessException(ErrorCode.TRANSACTION_NOT_FOUND));
```

### `interbank-service/src/main/java/com/pocketbank/transfer/InterbankTransferFlow.java`

**왜:** 고객 id 를 보류 요청까지 넘긴다.

```diff
diff --git a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/InterbankTransferFlow.java b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/InterbankTransferFlow.java
index d05b8c4..b7ab0c0 100644
--- a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/InterbankTransferFlow.java
+++ b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/InterbankTransferFlow.java
@@ -52,11 +52,12 @@ public class InterbankTransferFlow {
     // 보류가 거절되면(잔액 부족·한도·정지·락 충돌 등) 그 업무 오류를 그대로 던진다
     public InterbankTransferResult transfer(
             String idempotencyKey,
+            UUID customerId,
             String fromAccountNumber,
             String toBankCode,
             String toAccountNumber,
             BigDecimal amount) {
-        Claim claim = store.claim(idempotencyKey, fromAccountNumber, toBankCode, toAccountNumber, amount);
+        Claim claim = store.claim(idempotencyKey, customerId, fromAccountNumber, toBankCode, toAccountNumber, amount);
         if (!claim.created()) {
             // 보류 전이면 앞 요청이 아직 처리 중이다. 그 보류가 거절되면 이 송금 번호는 지워진다
             if (claim.transfer().status() == InterbankTransferStatus.REQUESTED) {
@@ -67,7 +68,7 @@ public class InterbankTransferFlow {
         UUID id = claim.transfer().transactionId();
         Hold hold;
         try {
-            hold = accountHolds.place(id, fromAccountNumber, amount);
+            hold = accountHolds.place(id, customerId, fromAccountNumber, amount);
         } catch (BusinessException rejected) {
             // 복구 작업이 먼저 "보류 없음"으로 무효를 남겼다. 송금 건은 그쪽이 닫는다
             if (rejected.errorCode() == ErrorCode.HOLD_VOIDED) {
@@ -98,8 +99,8 @@ public class InterbankTransferFlow {
         };
     }
 
-    public InterbankTransferResult find(String accountNumber, UUID transactionId) {
-        return store.find(accountNumber, transactionId);
+    public InterbankTransferResult find(UUID customerId, String accountNumber, UUID transactionId) {
+        return store.find(customerId, accountNumber, transactionId);
     }
 
     // 끝나지 않은 송금을 닫는다. 다시 보내지 않는다
```

### `interbank-service/src/main/java/com/pocketbank/transfer/AccountHolds.java`

**왜:** 보류 묶기에 고객 id.

```diff
diff --git a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/AccountHolds.java b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/AccountHolds.java
index 2f4c4bb..bd30e30 100644
--- a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/AccountHolds.java
+++ b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/AccountHolds.java
@@ -9,7 +9,8 @@ import java.util.UUID;
 // 함정: 결과 모름(RestClientException)이면 같은 번호로 다시 부르거나 무효(voidHold)로 확정한다
 interface AccountHolds {
 
-    Hold place(UUID holdId, String accountNumber, BigDecimal amount);
+    // 계정계가 customerId 로 계좌 주인을 확인한다. 남의 계좌면 ACCOUNT_NOT_FOUND
+    Hold place(UUID holdId, UUID customerId, String accountNumber, BigDecimal amount);
 
     Hold settle(UUID holdId);
```

### `interbank-service/src/main/java/com/pocketbank/transfer/AccountHoldsClient.java`

**왜:** 고객 id 헤더를 싣는다.

```diff
diff --git a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/AccountHoldsClient.java b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/AccountHoldsClient.java
index b7a7c3f..c0945de 100644
--- a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/AccountHoldsClient.java
+++ b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/AccountHoldsClient.java
@@ -1,6 +1,7 @@
 package com.pocketbank.transfer;
 
 import com.pocketbank.shared.ApiResponse;
+import com.pocketbank.shared.CustomerIdHeader;
 import com.pocketbank.shared.ServiceClients;
 import java.math.BigDecimal;
 import java.time.Instant;
@@ -28,10 +29,11 @@ class AccountHoldsClient implements AccountHolds {
     }
 
     @Override
-    public Hold place(UUID holdId, String accountNumber, BigDecimal amount) {
+    public Hold place(UUID holdId, UUID customerId, String accountNumber, BigDecimal amount) {
         return ServiceClients.data(restClient
                 .put()
                 .uri("/internal/holds/{holdId}", holdId)
+                .header(CustomerIdHeader.NAME, customerId.toString())
                 .body(new PlaceRequest(accountNumber, amount))
                 .retrieve()
                 .body(HOLD));
```

### `interbank-service/src/main/java/com/pocketbank/transfer/api/InterbankTransferController.java`

**왜:** 고객 id 헤더를 받는다.

```diff
diff --git a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/api/InterbankTransferController.java b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/api/InterbankTransferController.java
index 11b729b..8924811 100644
--- a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/api/InterbankTransferController.java
+++ b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/api/InterbankTransferController.java
@@ -1,6 +1,7 @@
 package com.pocketbank.transfer.api;
 
 import com.pocketbank.shared.ApiResponse;
+import com.pocketbank.shared.CustomerIdHeader;
 import com.pocketbank.shared.IdempotencyKeyHeader;
 import com.pocketbank.shared.ValidAccountNumber;
 import com.pocketbank.transfer.InterbankTransferFlow;
@@ -33,18 +34,26 @@ class InterbankTransferController {
 
     @PostMapping
     ApiResponse<InterbankTransferResponse> transfer(
+            @RequestHeader(CustomerIdHeader.NAME) UUID customerId,
             @RequestHeader(IdempotencyKeyHeader.NAME) @Pattern(regexp = IdempotencyKeyHeader.FORMAT)
                     String idempotencyKey,
             @PathVariable @ValidAccountNumber String accountNumber,
             @Valid @RequestBody InterbankTransferRequest request) {
         return ApiResponse.success(InterbankTransferResponse.from(flow.transfer(
-                idempotencyKey, accountNumber, request.toBankCode(), request.toAccountNumber(), request.amount())));
+                idempotencyKey,
+                customerId,
+                accountNumber,
+                request.toBankCode(),
+                request.toAccountNumber(),
+                request.amount())));
     }
 
     @GetMapping("/{transactionId}")
     ApiResponse<InterbankTransferResponse> find(
-            @PathVariable @ValidAccountNumber String accountNumber, @PathVariable UUID transactionId) {
-        return ApiResponse.success(InterbankTransferResponse.from(flow.find(accountNumber, transactionId)));
+            @RequestHeader(CustomerIdHeader.NAME) UUID customerId,
+            @PathVariable @ValidAccountNumber String accountNumber,
+            @PathVariable UUID transactionId) {
+        return ApiResponse.success(InterbankTransferResponse.from(flow.find(customerId, accountNumber, transactionId)));
     }
 
     // 은행 코드는 숫자 세 자리. 받는 계좌가 실제로 있는지는 상대 은행이 판단한다
```

### `channel-service/src/main/java/com/pocketbank/channel/client/DownstreamClient.java`

**왜:** 모든 내부 호출에 고객 id 헤더. 고객이 보낸 헤더는 넘기지 않고(요청을 새로 만든다) 토큰 값만 싣는다.

```diff
diff --git a/hyunsu/channel-service/src/main/java/com/pocketbank/channel/client/DownstreamClient.java b/hyunsu/channel-service/src/main/java/com/pocketbank/channel/client/DownstreamClient.java
index 60ae7f5..a01b805 100644
--- a/hyunsu/channel-service/src/main/java/com/pocketbank/channel/client/DownstreamClient.java
+++ b/hyunsu/channel-service/src/main/java/com/pocketbank/channel/client/DownstreamClient.java
@@ -1,12 +1,14 @@
 package com.pocketbank.channel.client;
 
 import com.pocketbank.shared.ApiResponse;
+import com.pocketbank.shared.CustomerIdHeader;
 import com.pocketbank.shared.IdempotencyKeyHeader;
 import com.pocketbank.shared.ServiceClients;
 import io.github.resilience4j.bulkhead.Bulkhead;
 import io.github.resilience4j.circuitbreaker.CircuitBreaker;
 import java.io.IOException;
 import java.net.URI;
+import java.util.UUID;
 import java.util.function.Function;
 import java.util.function.Supplier;
 import org.springframework.core.ParameterizedTypeReference;
@@ -31,19 +33,26 @@ public class DownstreamClient {
         this.bulkhead = bulkhead;
     }
 
-    public <T> T get(Function<UriBuilder, URI> uri, ParameterizedTypeReference<ApiResponse<T>> type) {
-        return call(
-                () -> ServiceClients.data(restClient.get().uri(uri).retrieve().body(type)));
+    // customerId 는 토큰에서 꺼낸 로그인 사용자 id 다. 내부 서비스가 이것으로 계좌 주인을 확인한다
+    public <T> T get(UUID customerId, Function<UriBuilder, URI> uri, ParameterizedTypeReference<ApiResponse<T>> type) {
+        return call(() -> ServiceClients.data(restClient
+                .get()
+                .uri(uri)
+                .header(CustomerIdHeader.NAME, customerId.toString())
+                .retrieve()
+                .body(type)));
     }
 
     // idempotencyKey 가 null 이면 헤더를 싣지 않는다(상태 변경처럼 다시 보내도 결과가 같은 요청)
     public <T> T post(
+            UUID customerId,
             Function<UriBuilder, URI> uri,
             String idempotencyKey,
             Object body,
             ParameterizedTypeReference<ApiResponse<T>> type) {
         return call(() -> {
-            RestClient.RequestBodySpec request = restClient.post().uri(uri);
+            RestClient.RequestBodySpec request =
+                    restClient.post().uri(uri).header(CustomerIdHeader.NAME, customerId.toString());
             if (idempotencyKey != null) {
                 request.header(IdempotencyKeyHeader.NAME, idempotencyKey);
             }
```

### `channel-service/src/main/java/com/pocketbank/channel/api/AccountController.java`

**왜:** 모든 공개 API 에서 토큰의 sub 를 고객 id 로 꺼내 넘기고, 내 계좌 목록 GET /api/accounts. "인증이 없어 누구나 거래한다" 주석을 지웠다.

```diff
diff --git a/hyunsu/channel-service/src/main/java/com/pocketbank/channel/api/AccountController.java b/hyunsu/channel-service/src/main/java/com/pocketbank/channel/api/AccountController.java
index 689dd8e..76da811 100644
--- a/hyunsu/channel-service/src/main/java/com/pocketbank/channel/api/AccountController.java
+++ b/hyunsu/channel-service/src/main/java/com/pocketbank/channel/api/AccountController.java
@@ -20,6 +20,8 @@ import java.util.UUID;
 import org.springframework.core.ParameterizedTypeReference;
 import org.springframework.http.HttpStatus;
 import org.springframework.http.ResponseEntity;
+import org.springframework.security.core.annotation.AuthenticationPrincipal;
+import org.springframework.security.oauth2.jwt.Jwt;
 import org.springframework.web.bind.annotation.GetMapping;
 import org.springframework.web.bind.annotation.PathVariable;
 import org.springframework.web.bind.annotation.PostMapping;
@@ -31,7 +33,8 @@ import org.springframework.web.bind.annotation.ResponseStatus;
 import org.springframework.web.bind.annotation.RestController;
 
 // 계좌 공개 REST API. 요청을 검증하고 계정계(계좌·거래)와 대외계(타행 송금) 내부 API 에 넘긴다
-// 아직 인증이 없어 계좌번호만 알면 누구나 거래·조회·정지·해지한다(알려진 보안 구멍)
+// 내부 API 에는 토큰의 sub(로그인 사용자 id)를 고객 id 헤더로 싣는다. 계좌 주인 확인은 계정계가 한다
+// 함정: 고객이 보낸 고객 id 헤더를 그대로 넘기지 않는다. 내부 서비스는 그 값을 믿는다
 // 응답 모양은 내부 API 와 같다. 채널계의 응답 타입으로 받아 다시 내보내 모르는 필드가 새지 않게 한다
 @RestController
 @RequestMapping("/api/accounts")
@@ -42,6 +45,8 @@ class AccountController {
 
     private static final ParameterizedTypeReference<ApiResponse<AccountResponse>> ACCOUNT =
             new ParameterizedTypeReference<>() {};
+    private static final ParameterizedTypeReference<ApiResponse<AccountsResponse>> ACCOUNTS =
+            new ParameterizedTypeReference<>() {};
     private static final ParameterizedTypeReference<ApiResponse<TransactionResponse>> TRANSACTION =
             new ParameterizedTypeReference<>() {};
     private static final ParameterizedTypeReference<ApiResponse<InternalTransactions>> TRANSACTIONS =
@@ -63,49 +68,63 @@ class AccountController {
     @PostMapping
     @ResponseStatus(HttpStatus.CREATED)
     ApiResponse<AccountResponse> open(
+            @AuthenticationPrincipal Jwt jwt,
             @RequestHeader(IdempotencyKeyHeader.NAME) @Pattern(regexp = IdempotencyKeyHeader.FORMAT)
                     String idempotencyKey,
             @Valid @RequestBody OpenAccountRequest request) {
-        return ApiResponse.success(
-                accountService.post(uri -> uri.path("/internal/accounts").build(), idempotencyKey, request, ACCOUNT));
+        return ApiResponse.success(accountService.post(
+                customerId(jwt), uri -> uri.path("/internal/accounts").build(), idempotencyKey, request, ACCOUNT));
+    }
+
+    // 로그인 사용자의 계좌. 개설 순서
+    @GetMapping
+    ApiResponse<AccountsResponse> accounts(@AuthenticationPrincipal Jwt jwt) {
+        return ApiResponse.success(accountService.get(
+                customerId(jwt), uri -> uri.path("/internal/accounts").build(), ACCOUNTS));
     }
 
     @PostMapping("/{accountNumber}/deposits")
     ApiResponse<TransactionResponse> deposit(
+            @AuthenticationPrincipal Jwt jwt,
             @RequestHeader(IdempotencyKeyHeader.NAME) @Pattern(regexp = IdempotencyKeyHeader.FORMAT)
                     String idempotencyKey,
             @PathVariable @ValidAccountNumber String accountNumber,
             @Valid @RequestBody AmountRequest request) {
-        return ApiResponse.success(moneyMovement(accountNumber, "deposits", idempotencyKey, request));
+        return ApiResponse.success(moneyMovement(customerId(jwt), accountNumber, "deposits", idempotencyKey, request));
     }
 
     @PostMapping("/{accountNumber}/withdrawals")
     ApiResponse<TransactionResponse> withdraw(
+            @AuthenticationPrincipal Jwt jwt,
             @RequestHeader(IdempotencyKeyHeader.NAME) @Pattern(regexp = IdempotencyKeyHeader.FORMAT)
                     String idempotencyKey,
             @PathVariable @ValidAccountNumber String accountNumber,
             @Valid @RequestBody AmountRequest request) {
-        return ApiResponse.success(moneyMovement(accountNumber, "withdrawals", idempotencyKey, request));
+        return ApiResponse.success(
+                moneyMovement(customerId(jwt), accountNumber, "withdrawals", idempotencyKey, request));
     }
 
     // 응답은 보내는 계좌의 결과다. 받는 사람의 이름·잔액은 보내는 사람에게 보여 주지 않는다
     @PostMapping("/{accountNumber}/transfers")
     ApiResponse<TransactionResponse> transfer(
+            @AuthenticationPrincipal Jwt jwt,
             @RequestHeader(IdempotencyKeyHeader.NAME) @Pattern(regexp = IdempotencyKeyHeader.FORMAT)
                     String idempotencyKey,
             @PathVariable @ValidAccountNumber String accountNumber,
             @Valid @RequestBody TransferRequest request) {
-        return ApiResponse.success(moneyMovement(accountNumber, "transfers", idempotencyKey, request));
+        return ApiResponse.success(moneyMovement(customerId(jwt), accountNumber, "transfers", idempotencyKey, request));
     }
 
     // 성공 200, 결과를 아직 모르면 202(돈은 보류, 상태 조회로 확인), 상대 은행이 처리하지 못했으면 422(보류 해제)
     @PostMapping("/{accountNumber}/interbank-transfers")
     ResponseEntity<ApiResponse<InterbankTransferResponse>> interbankTransfer(
+            @AuthenticationPrincipal Jwt jwt,
             @RequestHeader(IdempotencyKeyHeader.NAME) @Pattern(regexp = IdempotencyKeyHeader.FORMAT)
                     String idempotencyKey,
             @PathVariable @ValidAccountNumber String accountNumber,
             @Valid @RequestBody InterbankTransferRequest request) {
         InterbankTransferResponse result = interbankService.post(
+                customerId(jwt),
                 uri -> uri.path("/internal/accounts/{no}/interbank-transfers").build(accountNumber),
                 idempotencyKey,
                 request,
@@ -120,36 +139,44 @@ class AccountController {
 
     @GetMapping("/{accountNumber}/interbank-transfers/{transactionId}")
     ApiResponse<InterbankTransferResponse> interbankTransferStatus(
-            @PathVariable @ValidAccountNumber String accountNumber, @PathVariable UUID transactionId) {
+            @AuthenticationPrincipal Jwt jwt,
+            @PathVariable @ValidAccountNumber String accountNumber,
+            @PathVariable UUID transactionId) {
         return ApiResponse.success(interbankService.get(
+                customerId(jwt),
                 uri -> uri.path("/internal/accounts/{no}/interbank-transfers/{id}")
                         .build(accountNumber, transactionId),
                 INTERBANK_TRANSFER));
     }
 
     @PostMapping("/{accountNumber}/suspend")
-    ApiResponse<AccountResponse> suspend(@PathVariable @ValidAccountNumber String accountNumber) {
-        return ApiResponse.success(statusChange(accountNumber, "suspend"));
+    ApiResponse<AccountResponse> suspend(
+            @AuthenticationPrincipal Jwt jwt, @PathVariable @ValidAccountNumber String accountNumber) {
+        return ApiResponse.success(statusChange(customerId(jwt), accountNumber, "suspend"));
     }
 
     @PostMapping("/{accountNumber}/reactivate")
-    ApiResponse<AccountResponse> reactivate(@PathVariable @ValidAccountNumber String accountNumber) {
-        return ApiResponse.success(statusChange(accountNumber, "reactivate"));
+    ApiResponse<AccountResponse> reactivate(
+            @AuthenticationPrincipal Jwt jwt, @PathVariable @ValidAccountNumber String accountNumber) {
+        return ApiResponse.success(statusChange(customerId(jwt), accountNumber, "reactivate"));
     }
 
     @PostMapping("/{accountNumber}/close")
-    ApiResponse<AccountResponse> close(@PathVariable @ValidAccountNumber String accountNumber) {
-        return ApiResponse.success(statusChange(accountNumber, "close"));
+    ApiResponse<AccountResponse> close(
+            @AuthenticationPrincipal Jwt jwt, @PathVariable @ValidAccountNumber String accountNumber) {
+        return ApiResponse.success(statusChange(customerId(jwt), accountNumber, "close"));
     }
 
     // 응답은 요청한 계좌의 결과다. 이체 취소에서 상대 계좌의 잔액은 보여 주지 않는다
     @PostMapping("/{accountNumber}/transactions/{transactionId}/cancel")
     ApiResponse<TransactionResponse> cancel(
+            @AuthenticationPrincipal Jwt jwt,
             @RequestHeader(IdempotencyKeyHeader.NAME) @Pattern(regexp = IdempotencyKeyHeader.FORMAT)
                     String idempotencyKey,
             @PathVariable @ValidAccountNumber String accountNumber,
             @PathVariable UUID transactionId) {
         return ApiResponse.success(accountService.post(
+                customerId(jwt),
                 uri -> uri.path("/internal/accounts/{no}/transactions/{id}/cancel")
                         .build(accountNumber, transactionId),
                 idempotencyKey,
@@ -160,11 +187,13 @@ class AccountController {
     // 계정계의 커서(원장 줄 id)를 암호화해 내보내고, 받은 커서는 풀어서 넘긴다
     @GetMapping("/{accountNumber}/transactions")
     ApiResponse<TransactionsResponse> transactions(
+            @AuthenticationPrincipal Jwt jwt,
             @PathVariable @ValidAccountNumber String accountNumber,
             @RequestParam(required = false) String cursor,
             @RequestParam(defaultValue = "20") @Min(1) @Max(MAX_PAGE_SIZE) int size) {
         Long lineId = cursor == null ? null : cursorCodec.decode(accountNumber, cursor);
         InternalTransactions page = accountService.get(
+                customerId(jwt),
                 uri -> uri.path("/internal/accounts/{no}/transactions")
                         .queryParamIfPresent("cursor", Optional.ofNullable(lineId))
                         .queryParam("size", size)
@@ -174,17 +203,28 @@ class AccountController {
         return ApiResponse.success(new TransactionsResponse(page.items(), nextCursor));
     }
 
-    private TransactionResponse moneyMovement(String accountNumber, String action, String idempotencyKey, Object body) {
+    private TransactionResponse moneyMovement(
+            UUID customerId, String accountNumber, String action, String idempotencyKey, Object body) {
         return accountService.post(
+                customerId,
                 uri -> uri.path("/internal/accounts/{no}/{action}").build(accountNumber, action),
                 idempotencyKey,
                 body,
                 TRANSACTION);
     }
 
-    private AccountResponse statusChange(String accountNumber, String action) {
+    private AccountResponse statusChange(UUID customerId, String accountNumber, String action) {
         return accountService.post(
-                uri -> uri.path("/internal/accounts/{no}/{action}").build(accountNumber, action), null, null, ACCOUNT);
+                customerId,
+                uri -> uri.path("/internal/accounts/{no}/{action}").build(accountNumber, action),
+                null,
+                null,
+                ACCOUNT);
+    }
+
+    // 보안 설정이 /api/** 에 검증된 access token 을 요구해 여기 오면 jwt 가 있다. sub 는 사용자 id(UUID)다
+    private static UUID customerId(Jwt jwt) {
+        return UUID.fromString(jwt.getSubject());
     }
 
     // 빠진 값·형식만 여기서 거부한다. 업무 규칙(이름·금액)은 계정계가 본다
@@ -225,6 +265,8 @@ class AccountController {
         }
     }
 
+    record AccountsResponse(List<AccountResponse> accounts) {}
+
     record TransactionResponse(
             UUID transactionId, UUID originalTransactionId, Instant postedAt, AccountResponse account) {}
```

### `perf/seed-10m.sql`

**왜:** 성능 시드도 주인을 넣는다(계좌마다 다른 고객).

```diff
diff --git a/hyunsu/perf/seed-10m.sql b/hyunsu/perf/seed-10m.sql
index 84c0773..252bb74 100644
--- a/hyunsu/perf/seed-10m.sql
+++ b/hyunsu/perf/seed-10m.sql
@@ -17,8 +17,8 @@ CREATE FUNCTION pg_temp.pick(i bigint) RETURNS bigint IMMUTABLE LANGUAGE sql AS
   SELECT CASE WHEN (i * 2654435761) % 10 = 0 THEN 1 ELSE 2 + ((i * 2246822519) % 99999) END
 $$;
 
-INSERT INTO accounts (id, account_number, owner_name, balance, status, opened_at, held_amount)
-SELECT a, '110' || lpad(a::text, 9, '0'), '성능' || a, 0, 'ACTIVE', now() - interval '400 days', 0
+INSERT INTO accounts (id, account_number, owner_id, owner_name, balance, status, opened_at, held_amount)
+SELECT a, '110' || lpad(a::text, 9, '0'), md5(a::text)::uuid, '성능' || a, 0, 'ACTIVE', now() - interval '400 days', 0
   FROM generate_series(1, 100000) a;
 
 INSERT INTO journal_entries (id, entry_type, posted_at, status, public_id, accounting_date)
```

### `ROADMAP.md`

**왜:** 22-2 완료, 프로젝트 멈춤 결정.

```diff
diff --git a/hyunsu/ROADMAP.md b/hyunsu/ROADMAP.md
index cfd0a6e..dba1fd7 100644
--- a/hyunsu/ROADMAP.md
+++ b/hyunsu/ROADMAP.md
@@ -601,14 +601,15 @@ HTTP 타행 송금(13~15)에서 "결과 모름 · 재시도 · 보상"을 먼저
 
 ## 6부 — 보안·운영
 
-### 22. 사용자 인증 🟡 (`22-auth-1-channel-login.md`)
+### 22. 사용자 인증 🟡 (`22-auth-1-channel-login.md`, `22-auth-2-account-owner.md`)
 - 개념: 채널계 Spring Security, 내 계좌만 조회·이체, 사용자 테이블 도입, 멱등키 유일성 범위에 사용자 추가(Flyway 마이그레이션과 기존 멱등 기록 처리)
 - 재현: 다른 사람 계좌 ID로 조회 성공
 - 통과 기준: 남의 계좌 접근은 403/404
 - 사용자 결정(22): JWT, 채널계 전용 DB(사용자·refresh), RS256 + JWKS, access 15분 + refresh 회전(재사용 감지), FE 는 Next.js + next-auth(라우트 핸들러 프록시, 서버 액션 없음), 멱등키는 FE 가 결제 순간에 만든다
   - ✅ 1 채널계 로그인(가입·로그인·재발급·로그아웃, `/api/**` 보호)
-  - ⬜ 2 계좌 소유자 확인(내 계좌만)
+  - ✅ 2 계좌 소유자 확인(내 계좌만, 내 계좌 목록. 사용자 결정: 계정계가 주인 저장·확인, 채널계가 토큰 sub 를 내부 헤더로, 남의 계좌는 404)
   - ⬜ 3 Next.js FE
+- 사용자 결정(2026-12-15): 22-2 까지 하고 이 프로젝트를 멈춘다. 남은 레슨(22-3, 23 이후)과 리뷰에서 남긴 항목은 각 문서의 "남은 작업"에 있다
 
 ### 23. 민감정보 보호 ⬜
 - 개념: PIN 해싱, 계좌번호 마스킹, 개인정보 암호화, 로그에 비밀값 남기지 않기
```

## 테스트

| 테스트 | 변경 |
|---|---|
| `AccountOwnershipTest`(계정계, 새 파일) | 남의 계좌 입출금·이체·정지·해지·취소·내역·보류 404, 내 계좌번호로 남의 거래 취소 404 `TRANSACTION_NOT_FOUND`, 목록은 내 계좌만 개설순, 남이 같은 개설 키 → 422 `IDEMPOTENCY_KEY_REUSED`, 헤더 없으면 400, 주인 없는 예전 계좌는 못 쓰지만 이체는 받는다 |
| `InterbankTransferFlowTest` | 보류에 요청 고객 id 를 넘긴다, 남의 송금 상태는 없는 송금처럼, 남이 같은 멱등키 → 422 |
| `AccountHoldsClientTest` | 보류 묶기 요청에 고객 id 헤더 |
| 채널계 `AccountControllerTest` | 고객이 보낸 `X-Customer-Id` 가 아니라 토큰 sub 를 싣는다, 타행 송금 상태 조회에도 싣는다, 내 계좌 목록 |
| `TransactionNotificationTest`(system-test) | 실제 프로세스로: 다른 사용자가 내 계좌에서 출금 → 404 `ACCOUNT_NOT_FOUND` |
| `AccountApiLockTest` | 없는 계좌 대신 주인 있는 계좌를 열어 쓴다(주인 확인이 락보다 먼저라) |
| 계정계 테스트 다수, `TestCustomers`(새 파일) | 바뀐 시그니처에 고정 고객 id, SQL 로 넣는 계좌에 `owner_id`, 컨트롤러 테스트는 기본 헤더 |
| 대외계 테스트 다수, `FakeAccountHolds` | 바뀐 시그니처, 받은 고객 id 기록 |
| `RunningServices` | 가입 아이디를 받게, 내부 API 직접 호출용 고객 id(토큰 sub) |

## 검증

- `./gradlew check` 종료 코드 **0**(4분 42초, system-test 6개 포함 — 실제 서비스 프로세스를 띄워 돌았다)
- 재현 → 수정: `AccountOwnershipTest` 11개 실패 → 통과. 예전 계좌 테스트는 체크 제약이 있을 때 실패 → 제약을 빼고 통과(검토 결과 1번)
- 돌연변이(지우거나 바꾸면 테스트가 잡는지), 6개 모두 잡힘:

| 바꾼 것 | 잡은 테스트 |
|---|---|
| 출금의 `requireOwner` 삭제 | 남의_계좌에_입출금하면_404이고_잔액은_그대로다 |
| 이체에서 받는 계좌의 주인을 확인 | 남의_계좌에서_이체하면_404이고_내_계좌로는_보낼_수_있다 |
| 개설 해시에서 고객 id 빼기 | 같은_개설_멱등키를_남이_쓰면_첫_계좌를_돌려주지_않는다 |
| 타행 송금 조회의 고객 필터 삭제 | 남의_송금_상태는_없는_송금처럼_답한다 |
| 타행 송금 해시에서 고객 id 빼기 | 남이_같은_멱등키로_보내면_첫_송금을_돌려주지_않는다 |
| 채널계가 고객 id 헤더를 싣지 않음 | 내부_API에는_고객이_보낸_값이_아니라_토큰의_사용자_id를_고객_id로_싣는다 |

- 비판 에이전트 2개(권한 우회, 기존 동작 회귀): 결과는 아래 검토 결과

## 검토 결과

**MUST FIX (고침)**

1. 처음엔 `owner_id`·`customer_id` 에 `CHECK (… IS NOT NULL) NOT VALID` 를 걸었다. `NOT VALID` 는 기존 행 검사만 건너뛰고 **그 행을 UPDATE 하면 다시 검사한다**(에이전트가 PostgreSQL 18 에서 재현). 배포 전 계좌로 들어오는 이체, 그 계좌의 보류 해제, 예전 송금 건을 복구 작업이 닫는 UPDATE 가 모두 실패해 돈이 묶인 채 남는다. 주인을 알 수 없는 기존 행을 채울 방법이 없어 DB 제약을 빼고, 새 행은 엔티티 `nullable = false` + `requireNonNull`(계좌)과 필수 헤더(송금 건)로 지킨다. 재현 테스트: 주인_열이_생기기_전_계좌는_아무도_쓰지_못하지만_이체는_받는다

**SHOULD IMPROVE (고침)**

2. 테스트 공백: "내 계좌번호 + 남의 거래 번호" 취소 테스트가 없었다(코드는 막고 있었다). 추가

**DEFER**

3. 이체로 받는 계좌의 존재·상태를 알아낼 수 있다(없음 404 / 해지 `TRANSFER_RECEIVER_CLOSED` / 있음 잔액 부족). 이번 변경 전부터 있던 것이고 ROADMAP 레슨 6 에 "수취인 조회로 알려 주는 정보, 호출 횟수 제한·마스킹(23)으로 막는다"로 정해 둔 정책이다
4. 보낸 사람이 같은 영업일에 이체를 취소하면 받은 사람 동의 없이 돈을 되가져간다(레슨 8a 정책). 실제 착오송금 반환은 받는 사람 동의를 거친다. 업무 정책 결정이 필요하다
5. 배포 전에 만든 개설·타행 송금 멱등 기록은 해시가 달라져, 같은 키로 재시도하면 422 다. 개설은 새 목록 API 로 확인할 수 있다. 예전 타행 송금 건(고객 id NULL)은 고객에게 보이지 않고 복구 작업만 닫는다. 운영 데이터가 없는 학습 프로젝트라 마이그레이션 보정은 하지 않았다
6. V34 `CREATE INDEX CONCURRENTLY` 가 실패하면 INVALID 인덱스가 남아 재실행이 막힌다. 수동 `DROP INDEX` 가 필요하다(V31·V32 도 같다)
7. 탈퇴·정지 사용자의 access token 은 남은 15분 동안 거래할 수 있다. 계정계는 사용자 상태를 모른다
8. 보류 확정·해제·무효, 내부 API 전체는 내부망만 믿는다. 서비스 간 인증(레슨 18)에서 다룬다

**ALTERNATIVE**

- 계정계·대외계가 JWT 를 직접 검증(제로 트러스트). 내부 헤더 위조가 불가능해지지만 세 서비스 모두 보안 설정·키 배포가 필요하다
- 주인 확인을 잠금 조회에 합치기(`WHERE account_number = ? AND owner_id = ?`): 조회 한 번을 줄이지만 거절된 요청도 락을 잡는다. 지금은 락 전에 거르는 쪽을 골랐다

**KEEP**

- 잠금 밖 주인 확인: 주인이 바뀌지 않아 확인~거래 사이 경쟁이 없다(권한 V11·V23 으로 확인). 비용은 요청당 인덱스 조회 한 번
- 멱등키를 고객과 무관한 전역 범위로 둔 것: 남의 키를 쓰면 422 라 키가 쓰였다는 것만 알 수 있고, 키는 무작위 UUID 라 실익이 없다

## 바뀐 파일

운영: 위 "운영 코드" 목록. 테스트: account-service 테스트 21개(새 `AccountOwnershipTest`·`TestCustomers`), interbank-service 테스트 8개, channel-service `AccountControllerTest`, system-test 3개. 문서: 이 파일.

## 로컬 실행 확인 (2026-12-15)

`docker compose --profile apps up` 로 서비스 8개(postgres·kafka·redis·fake-bank + 앱 4개)를 띄워 공개 API(`127.0.0.1:8080`)로 확인했다. 코드 변경 없음.

- 기존 데이터 위 마이그레이션: 로컬 DB 는 V13 에 멈춰 있고 계좌가 0건이라, V13 스키마 그대로 예전 계좌 2개·전표 2건(입금·이체)을 넣고 띄웠다. V14~V34 21개가 성공(0.3초). 예전 계좌는 `owner_id` NULL 로 남았다
- `.env` 에 빠진 키 9개(대외계·알림·채널계 DB 비밀번호, 서명 키, Sentry)를 `.env.example` 의 `openssl` 명령으로 채우고, 이미 있는 볼륨이라 `initdb` 02~04 스크립트를 직접 돌려 DB 를 만들었다

| 확인 | 결과 |
|---|---|
| 가입 2명, 계좌 개설 2개, 입금 5만·이체 1만 | 201·200, 보낸 계좌 잔액 4만 |
| 내 계좌 → 예전 계좌(주인 NULL)로 이체 | 200(받는다) |
| 예전 계좌에 입금 | 404 `ACCOUNT_NOT_FOUND`(아무도 못 쓴다) |
| 내 계좌 목록 / 다른 사용자의 목록 | 내 계좌 2개 / 0개 |
| 다른 사용자가 내 계좌 출금·내역 | 404·404 |
| 다른 사용자가 `X-Customer-Id` 에 내 id 를 넣어 출금 | 404(채널계가 무시) |
| 타행 송금 2천 → 같은 멱등키로 재요청 | SUCCEEDED, 같은 거래번호 |
| 타행 송금 상태: 나 / 다른 사용자 | SUCCEEDED / 404 |

DB 직접 조회:

- 새 계좌 2개의 `owner_id` 가 토큰 sub 와 같다
- 잔액 = 원장 합계인 계좌가 4개 전부(예전 계좌 포함), 불일치 0
- 시산표 차변 76,000 = 대변 76,000, 불균형 전표 0
- 예전 전표의 회계일은 V16 이 한국 날짜로 채웠다
- 보류 SETTLED 2,000, 대외계 송금 건은 SUCCEEDED 이고 `customer_id` 가 맞다
- 알림 서비스에 알림 6건이 저장됐다

## 남은 작업

- 위 DEFER 3~8
- 22-3 Next.js FE, 레슨 23 이후: 프로젝트를 멈춰 하지 않는다
- 전체 리뷰에서 남긴 것: 타행 복구 작업의 업무 오류를 Sentry "예상 못 한 오류"로 보냄, 정산 대사의 예상 못 한 오류가 WARNING, `HoldReconciliationJob`·`TraceIdFilter`·`DownstreamClients` 의 `@Value`, `SchedulerLockConfig` 주석(`26-perf-2` 문서)

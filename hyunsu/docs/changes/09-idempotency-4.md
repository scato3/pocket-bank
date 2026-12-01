# 레슨 9 · ④-a HTTP Idempotency-Key 헤더

- 범위: 입금·출금·이체·취소 HTTP에 `Idempotency-Key` 헤더 필수, `AccountApi`는 키 있는 메서드만. 키 없는 서비스 메서드 정리와 테스트 호출 정리는 ④-b
- 상태: 커밋 전
- 파일: 운영 2개(`AccountController`, `AccountApi`), 테스트 2개(`AccountControllerTest`, `AccountApiTest`)

---

## 실제 요청

```
POST /api/accounts/100-…01/deposits      Idempotency-Key: 6f1c…   {"amount":1000}  → 200 {잔액 1000}
POST /api/accounts/100-…01/deposits      Idempotency-Key: 6f1c…   {"amount":1000}  → 200 (같은 응답, 입금 안 함)
POST /api/accounts/100-…01/deposits      Idempotency-Key: 6f1c…   {"amount":2000}  → 422 IDEMPOTENCY_KEY_REUSED
POST /api/accounts/100-…01/deposits      (헤더 없음)                                → 400 INVALID_REQUEST, 처리 안 함
POST /api/accounts/100-…01/deposits      Idempotency-Key: a b                       → 400 INVALID_REQUEST
```

## 설계

- **헤더:** `@RequestHeader("Idempotency-Key") @Pattern(regexp = "[A-Za-z0-9_-]{1,255}")`. 없으면 `MissingRequestHeaderException`, 형식이 틀리면 Spring 내장 메서드 검증(이 컨트롤러의 쪽 크기 `@Min/@Max`와 같은 길) → 전역 처리기 → 400 `INVALID_REQUEST`. 255는 V13 컬럼 길이다.
- **`@RequestHeader`를 묶은 어노테이션을 못 만든 이유:** `@RequestHeader`는 매개변수에만 붙고 다른 어노테이션에 붙일 수 없다(`@Target(PARAMETER)`). 헤더 이름과 형식을 상수로 두고 네 곳에 적는다.
- **따옴표 형식:** IETF 초안은 키를 따옴표로 감싼 문자열(sf-string, `"uuid"`)로 정하지만, Stripe 등 실무 API처럼 따옴표 없는 값만 받는다. 초안을 그대로 따르는 클라이언트는 400을 받는다.
- **`AccountApi`:** 돈이 움직이는 네 거래는 키 있는 메서드만 연다. 다른 모듈이 키 없이 돈을 움직일 공개 경로가 없다(서비스의 키 없는 public 메서드는 ④-b에서 없앤다).
- **재생 응답:** 첫 응답과 본문까지 같다(잔액도 그때 값, IETF 초안·Stripe와 같은 동작).

| 다른 방식 | 판단 |
|---|---|
| 키가 없을 때 전용 코드 `IDEMPOTENCY_KEY_REQUIRED` | 클라이언트가 "헤더 누락"과 "본문 오류"를 구분할 수 있다. 오류 코드 체계는 레슨 10에서 정한다 |
| 따옴표 형식도 받아 앞뒤 `"`를 벗기기 | 초안을 따르는 클라이언트도 받지만 `"abc"`와 `abc`를 같은 키로 볼지 등 범위가 늘어난다 |

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/AccountApi.java b/hyunsu/src/main/java/com/pocketbank/account/AccountApi.java
index abec60b..bd6652a 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/AccountApi.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/AccountApi.java
@@ -24,16 +24,18 @@ public class AccountApi {
         return accountService.open(ownerName);
     }
 
-    public AccountResult deposit(String accountNumber, BigDecimal amount) {
-        return accountService.deposit(accountNumber, amount);
+    // 돈이 움직이는 거래는 멱등키가 있어야만 부를 수 있다(레슨 9 사용자 결정). 같은 키로 다시 오면 첫 결과를 돌려준다
+    public AccountResult deposit(IdempotencyKey key, String accountNumber, BigDecimal amount) {
+        return accountService.deposit(key, accountNumber, amount);
     }
 
-    public AccountResult withdraw(String accountNumber, BigDecimal amount) {
-        return accountService.withdraw(accountNumber, amount);
+    public AccountResult withdraw(IdempotencyKey key, String accountNumber, BigDecimal amount) {
+        return accountService.withdraw(key, accountNumber, amount);
     }
 
-    public AccountResult transfer(String fromAccountNumber, String toAccountNumber, BigDecimal amount) {
-        return accountService.transfer(fromAccountNumber, toAccountNumber, amount);
+    public AccountResult transfer(
+            IdempotencyKey key, String fromAccountNumber, String toAccountNumber, BigDecimal amount) {
+        return accountService.transfer(key, fromAccountNumber, toAccountNumber, amount);
     }
 
     public AccountResult suspend(String accountNumber) {
@@ -48,8 +50,8 @@ public class AccountApi {
         return accountService.close(accountNumber);
     }
 
-    public AccountResult cancel(String accountNumber, UUID transactionNumber) {
-        return accountService.cancel(accountNumber, transactionNumber);
+    public AccountResult cancel(IdempotencyKey key, String accountNumber, UUID transactionNumber) {
+        return accountService.cancel(key, accountNumber, transactionNumber);
     }
 
     public TransactionPage transactions(String accountNumber, Long cursor, int size) {
diff --git a/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java b/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
index 17252cc..4e265f6 100644
--- a/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
+++ b/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
@@ -3,6 +3,7 @@ package com.pocketbank.channel.api;
 import com.pocketbank.account.AccountApi;
 import com.pocketbank.account.AccountResult;
 import com.pocketbank.account.AccountStatus;
+import com.pocketbank.account.IdempotencyKey;
 import com.pocketbank.account.TransactionPage;
 import com.pocketbank.shared.ApiResponse;
 import jakarta.validation.Valid;
@@ -10,6 +11,7 @@ import jakarta.validation.constraints.Max;
 import jakarta.validation.constraints.Min;
 import jakarta.validation.constraints.NotBlank;
 import jakarta.validation.constraints.NotNull;
+import jakarta.validation.constraints.Pattern;
 import jakarta.validation.constraints.Positive;
 import jakarta.validation.constraints.Size;
 import java.math.BigDecimal;
@@ -21,6 +23,7 @@ import org.springframework.web.bind.annotation.GetMapping;
 import org.springframework.web.bind.annotation.PathVariable;
 import org.springframework.web.bind.annotation.PostMapping;
 import org.springframework.web.bind.annotation.RequestBody;
+import org.springframework.web.bind.annotation.RequestHeader;
 import org.springframework.web.bind.annotation.RequestMapping;
 import org.springframework.web.bind.annotation.RequestParam;
 import org.springframework.web.bind.annotation.ResponseStatus;
@@ -30,6 +33,12 @@ import org.springframework.web.bind.annotation.RestController;
 @RequestMapping("/api/accounts")
 class AccountController {
 
+    // 돈이 움직이는 요청(입금·출금·이체·취소)의 멱등키 헤더(레슨 9). 없거나 형식이 틀리면 400 INVALID_REQUEST 다
+    // 영문·숫자·하이픈·밑줄 1~255자(UUID 가 들어간다). 255 는 저장 컬럼(V13) 길이다
+    // IETF 초안은 따옴표로 감싼 문자열("uuid")을 쓰지만 따옴표 없는 값만 받는다(Stripe 등 실무 API 와 같다). 따옴표를 보내면 400
+    static final String IDEMPOTENCY_KEY = "Idempotency-Key";
+    static final String IDEMPOTENCY_KEY_FORMAT = "[A-Za-z0-9_-]{1,255}";
+
     private final AccountApi accountApi;
     private final CursorCodec cursorCodec;
 
@@ -44,27 +53,34 @@ class AccountController {
         return ApiResponse.success(AccountResponse.from(accountApi.open(request.ownerName())));
     }
 
-    // 멱등키가 없어 같은 요청을 다시 보내면 두 번 입금된다. 레슨 9 에서 막는다
     @PostMapping("/{accountNumber}/deposits")
     ApiResponse<AccountResponse> deposit(
-            @PathVariable String accountNumber, @Valid @RequestBody DepositRequest request) {
-        return ApiResponse.success(AccountResponse.from(accountApi.deposit(accountNumber, request.amount())));
+            @RequestHeader(IDEMPOTENCY_KEY) @Pattern(regexp = IDEMPOTENCY_KEY_FORMAT) String idempotencyKey,
+            @PathVariable String accountNumber,
+            @Valid @RequestBody DepositRequest request) {
+        return ApiResponse.success(AccountResponse.from(
+                accountApi.deposit(new IdempotencyKey(idempotencyKey), accountNumber, request.amount())));
     }
 
-    // 인증이 없어 계좌번호만 알면 누구나 출금한다(레슨 22). 멱등키도 없어 같은 요청을 다시 보내면 두 번 출금된다(레슨 9)
+    // 인증이 없어 계좌번호만 알면 누구나 출금한다(레슨 22)
     @PostMapping("/{accountNumber}/withdrawals")
     ApiResponse<AccountResponse> withdraw(
-            @PathVariable String accountNumber, @Valid @RequestBody WithdrawalRequest request) {
-        return ApiResponse.success(AccountResponse.from(accountApi.withdraw(accountNumber, request.amount())));
+            @RequestHeader(IDEMPOTENCY_KEY) @Pattern(regexp = IDEMPOTENCY_KEY_FORMAT) String idempotencyKey,
+            @PathVariable String accountNumber,
+            @Valid @RequestBody WithdrawalRequest request) {
+        return ApiResponse.success(AccountResponse.from(
+                accountApi.withdraw(new IdempotencyKey(idempotencyKey), accountNumber, request.amount())));
     }
 
     // 응답은 보내는 계좌의 결과다. 받는 사람의 이름·잔액은 보내는 사람에게 보여 줄 정보가 아니다
-    // 인증이 없어 계좌번호만 알면 남의 돈을 옮길 수 있고(레슨 22), 멱등키가 없어 다시 보내면 두 번 이체된다(레슨 9)
+    // 인증이 없어 계좌번호만 알면 남의 돈을 옮길 수 있다(레슨 22)
     @PostMapping("/{accountNumber}/transfers")
     ApiResponse<AccountResponse> transfer(
-            @PathVariable String accountNumber, @Valid @RequestBody TransferRequest request) {
-        return ApiResponse.success(
-                AccountResponse.from(accountApi.transfer(accountNumber, request.toAccountNumber(), request.amount())));
+            @RequestHeader(IDEMPOTENCY_KEY) @Pattern(regexp = IDEMPOTENCY_KEY_FORMAT) String idempotencyKey,
+            @PathVariable String accountNumber,
+            @Valid @RequestBody TransferRequest request) {
+        return ApiResponse.success(AccountResponse.from(accountApi.transfer(
+                new IdempotencyKey(idempotencyKey), accountNumber, request.toAccountNumber(), request.amount())));
     }
 
     // 상태 변경은 동작마다 경로를 둔다. 전이마다 규칙이 달라(해지는 잔액 0원) PATCH {status} 로 값만 바꾸는 모양이 맞지 않고,
@@ -87,11 +103,15 @@ class AccountController {
 
     // 거래 취소. 거래번호는 내역 응답의 transactionId 다. UUID 로 받아 형식이 틀리면 400 INVALID_REQUEST 가 된다
     // 응답은 요청한 계좌의 결과다(이체 취소에서 상대 계좌의 잔액은 보여 주지 않는다)
-    // 같은 요청을 다시 보내면 두 번째는 TRANSACTION_ALREADY_CANCELED 라 돈이 두 번 움직이지 않는다. 다만 응답을 못 받고 다시 보낸
-    // 클라이언트는 성공을 실패로 오해할 수 있다(레슨 9). 인증이 없어 계좌번호와 거래번호만 알면 누구나 취소한다(레슨 22)
+    // 같은 멱등키로 다시 보내면 첫 결과를 받는다. 다른 키로 같은 거래를 다시 취소하면 TRANSACTION_ALREADY_CANCELED 다
+    // 인증이 없어 계좌번호와 거래번호만 알면 누구나 취소한다(레슨 22)
     @PostMapping("/{accountNumber}/transactions/{transactionId}/cancel")
-    ApiResponse<AccountResponse> cancel(@PathVariable String accountNumber, @PathVariable UUID transactionId) {
-        return ApiResponse.success(AccountResponse.from(accountApi.cancel(accountNumber, transactionId)));
+    ApiResponse<AccountResponse> cancel(
+            @RequestHeader(IDEMPOTENCY_KEY) @Pattern(regexp = IDEMPOTENCY_KEY_FORMAT) String idempotencyKey,
+            @PathVariable String accountNumber,
+            @PathVariable UUID transactionId) {
+        return ApiResponse.success(AccountResponse.from(
+                accountApi.cancel(new IdempotencyKey(idempotencyKey), accountNumber, transactionId)));
     }
 
     // 커서가 없으면 최근 거래부터. 다음 쪽은 응답의 nextCursor 를 그대로 보낸다
```

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `AccountControllerTest` | 돈이 움직이는 모든 POST에 새 키를 붙이는 도우미 / 같은 키 재요청은 같은 응답, 한 번만 입금 / 같은 키 다른 금액 422 / 키 없이 입금·출금·이체·취소 400, 처리 안 함 / 형식이 틀린 키(`" "`, `"a b"`, `"a:b"`, 256자) 400 |
| `AccountApiTest` | 키 있는 호출로 |

## 검증

- **재현 → 수정:** 새 HTTP 테스트가 모두 실패(헤더를 무시해 같은 키로 두 번 입금, 키 없이도 200) → 헤더·`AccountApi` 전환 → 통과
- **`./gradlew check --rerun-tasks`:** 종료 코드 0, 테스트 386개 통과

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음 | — |
| SHOULD IMPROVE | IETF 초안의 따옴표 형식을 받지 않는다는 걸 적어 두기 | 컨트롤러 주석, 위 설계 |
| SHOULD IMPROVE | ROADMAP ④를 ④-a/④-b로, 묶음 문서 | 이 문서 |
| ALTERNATIVE | 위 표 | — |
| DEFER | 정지·해지 재요청 422 오해(ROADMAP 레슨 9 재현 사례)와 계좌 개설 재시도로 계좌가 둘 생기는 문제는 이번 범위(돈이 움직이는 4개, 사용자 결정) 밖 / 인증 전 키 범위(레슨 22) / `" "` 헤더가 어느 경로로 400이 되는지(HTTP가 앞뒤 공백을 잘라 빈 값이 됨, 확인 안 함 — 결과는 400) | 이후 |
| KEEP | 헤더 이름·형식 상수, 형식 검증은 채널계·빈 값은 계정계, `AccountApi`는 키 있는 메서드만 | — |

## 바뀐 파일

```
 M src/main/java/com/pocketbank/account/AccountApi.java
 M src/main/java/com/pocketbank/channel/api/AccountController.java
 M src/test/java/com/pocketbank/account/AccountApiTest.java
 M src/test/java/com/pocketbank/channel/api/AccountControllerTest.java
 M ROADMAP.md
 M docs/changes/09-idempotency.md
?? docs/changes/09-idempotency-4.md
```

## 남은 작업

④-b 키 없는 공개 서비스 메서드를 `@Transactional` 없는 private 구현(`performDeposit` 등)으로, 테스트 호출 약 130곳을 키 있는 호출로(테스트 정리 한 묶음). 레슨 9 다음 후보: 정지·해지·개설 재시도 문제

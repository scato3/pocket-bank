# 레슨 10 · 레슨 11 전 보완 ①-b HTTP 응답 계약

- 범위: 입금·출금·이체·취소의 HTTP 응답을 거래와 계좌로 나눈다. 같은 경로에서 모양을 바꾼다
- 상태: 커밋 전. ①-a(`10-review-fixes-1.md`)도 커밋 전이다. 아래 diff는 커밋된 상태 기준이라 ①-a가 컨트롤러에 임시로 넣은 `.account()`는 보이지 않는다
- 사용자 결정:
  - 거래와 계좌를 나눈다(호환 깨짐).
  - `/api/v2` 같은 새 경로를 따로 만들지 않고 같은 경로에서 바꾼다.
- 파일: 운영 1개(`AccountController`), 테스트 1개(`AccountControllerTest`)

---

## 응답 모양

```
전: data = {accountNumber, ownerName, balance, status, openedAt}
후: data = {transactionId, originalTransactionId, postedAt, account: {accountNumber, ownerName, balance, status, openedAt}}
```

| 칸 | 값 |
|---|---|
| `transactionId` | 이번 거래의 번호. 취소면 역분개 거래의 번호이고, 거래 내역의 취소 줄과 같다. 같은 멱등키로 다시 보내면 처음 번호 그대로다 |
| `originalTransactionId` | 취소한 원거래 번호. 취소가 아니면 `null`(칸은 늘 있다) |
| `postedAt` | 거래 시각(UTC, `Instant`) |
| `account` | 거래 뒤 계좌 상태. 이체는 보낸 계좌만 담는다(받는 사람 정보는 싣지 않는다) |

- 칸은 늘 싣고 값만 null로 둔다. `ApiResponse`가 이미 `data: null`을 그대로 내보내는 방식이라 이에 맞췄다. 클라이언트가 받는 응답의 칸 목록도 늘 같다(서브 에이전트 확인).
- **예전 멱등 기록을 재생할 때:** 거래번호가 생기기 전에 처리된 요청을 같은 멱등키로 다시 보내면 `transactionId`·`postedAt`이 null이다. 응답 모양도 처음 받은 응답(평평한 계좌 모양)과 다른 새 모양이다. 응답 형식을 바꿨기 때문에 "재요청하면 처음과 같은 응답"이 깨지는 경우가 생긴다. 이 경우는 멱등 기록 보존 기간이 지나면 사라진다.
- 계정계 결과(`TransactionResult`)를 그대로 내보내지 않고 API 전용 `TransactionResponse`로 옮긴다. 계좌 상태 enum 매핑은 `AccountResponse.from`을 그대로 쓴다.

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java b/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
index 2081666..3e3d11c 100644
--- a/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
+++ b/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
@@ -5,6 +5,7 @@ import com.pocketbank.account.AccountResult;
 import com.pocketbank.account.AccountStatus;
 import com.pocketbank.account.IdempotencyKey;
 import com.pocketbank.account.TransactionPage;
+import com.pocketbank.account.TransactionResult;
 import com.pocketbank.shared.ApiResponse;
 import com.pocketbank.shared.ValidationCode.InvalidAccountNumber;
 import com.pocketbank.shared.ValidationCode.InvalidAmount;
@@ -57,32 +58,32 @@ class AccountController {
     }
 
     @PostMapping("/{accountNumber}/deposits")
-    ApiResponse<AccountResponse> deposit(
+    ApiResponse<TransactionResponse> deposit(
             @RequestHeader(IDEMPOTENCY_KEY) @Pattern(regexp = IDEMPOTENCY_KEY_FORMAT) String idempotencyKey,
             @PathVariable @ValidAccountNumber(payload = InvalidAccountNumber.class) String accountNumber,
             @Valid @RequestBody DepositRequest request) {
-        return ApiResponse.success(AccountResponse.from(
+        return ApiResponse.success(TransactionResponse.from(
                 accountApi.deposit(new IdempotencyKey(idempotencyKey), accountNumber, request.amount())));
     }
 
     // 인증이 없어 계좌번호만 알면 누구나 출금한다(레슨 22)
     @PostMapping("/{accountNumber}/withdrawals")
-    ApiResponse<AccountResponse> withdraw(
+    ApiResponse<TransactionResponse> withdraw(
             @RequestHeader(IDEMPOTENCY_KEY) @Pattern(regexp = IDEMPOTENCY_KEY_FORMAT) String idempotencyKey,
             @PathVariable @ValidAccountNumber(payload = InvalidAccountNumber.class) String accountNumber,
             @Valid @RequestBody WithdrawalRequest request) {
-        return ApiResponse.success(AccountResponse.from(
+        return ApiResponse.success(TransactionResponse.from(
                 accountApi.withdraw(new IdempotencyKey(idempotencyKey), accountNumber, request.amount())));
     }
 
     // 응답은 보내는 계좌의 결과다. 받는 사람의 이름·잔액은 보내는 사람에게 보여 줄 정보가 아니다
     // 인증이 없어 계좌번호만 알면 남의 돈을 옮길 수 있다(레슨 22)
     @PostMapping("/{accountNumber}/transfers")
-    ApiResponse<AccountResponse> transfer(
+    ApiResponse<TransactionResponse> transfer(
             @RequestHeader(IDEMPOTENCY_KEY) @Pattern(regexp = IDEMPOTENCY_KEY_FORMAT) String idempotencyKey,
             @PathVariable @ValidAccountNumber(payload = InvalidAccountNumber.class) String accountNumber,
             @Valid @RequestBody TransferRequest request) {
-        return ApiResponse.success(AccountResponse.from(accountApi.transfer(
+        return ApiResponse.success(TransactionResponse.from(accountApi.transfer(
                 new IdempotencyKey(idempotencyKey), accountNumber, request.toAccountNumber(), request.amount())));
     }
 
@@ -112,11 +113,11 @@ class AccountController {
     // 같은 멱등키로 다시 보내면 첫 결과를 받는다. 다른 키로 같은 거래를 다시 취소하면 TRANSACTION_ALREADY_CANCELED 다
     // 인증이 없어 계좌번호와 거래번호만 알면 누구나 취소한다(레슨 22)
     @PostMapping("/{accountNumber}/transactions/{transactionId}/cancel")
-    ApiResponse<AccountResponse> cancel(
+    ApiResponse<TransactionResponse> cancel(
             @RequestHeader(IDEMPOTENCY_KEY) @Pattern(regexp = IDEMPOTENCY_KEY_FORMAT) String idempotencyKey,
             @PathVariable @ValidAccountNumber(payload = InvalidAccountNumber.class) String accountNumber,
             @PathVariable UUID transactionId) {
-        return ApiResponse.success(AccountResponse.from(
+        return ApiResponse.success(TransactionResponse.from(
                 accountApi.cancel(new IdempotencyKey(idempotencyKey), accountNumber, transactionId)));
     }
 
@@ -188,6 +189,21 @@ class AccountController {
         }
     }
 
+    // 돈이 움직인 거래의 응답. 이번 거래번호로 내역을 다시 조회하지 않고도 거래를 확인·취소할 수 있다
+    // originalTransactionId 는 취소일 때만 있다(취소한 원거래). 거래번호가 생기기 전에 처리된 요청을 같은 멱등키로 다시 보내면
+    // transactionId·postedAt 이 null 이다
+    record TransactionResponse(
+            UUID transactionId, UUID originalTransactionId, Instant postedAt, AccountResponse account) {
+
+        static TransactionResponse from(TransactionResult result) {
+            return new TransactionResponse(
+                    result.transactionId(),
+                    result.originalTransactionId(),
+                    result.postedAt(),
+                    AccountResponse.from(result.account()));
+        }
+    }
+
     record TransactionsResponse(List<Item> items, String nextCursor) {
 
         static TransactionsResponse from(TransactionPage page, String nextCursor) {
```

## 테스트 변경

| 테스트 | 확인 |
|---|---|
| 입금·출금 | 잔액은 `data.account`에서 읽는다. `transactionId`가 내역의 최신 거래 번호와 같다. `postedAt`이 있고, `originalTransactionId`는 null이다(칸은 있다) |
| 이체 | 위와 같고, 받는 사람 정보가 없다 |
| 입금 취소 | `originalTransactionId`가 원거래 번호다. `transactionId`는 내역의 취소 줄 번호이고 원거래와 다르다. `postedAt`이 있다 |
| 입금 응답의 거래번호로 바로 취소(새 테스트) | 내역을 조회하지 않고 응답의 `transactionId`로 취소한다. 이 묶음의 목적이다 |
| 같은 멱등키로 취소 재요청(새 테스트) | 원거래 번호까지 응답 본문이 처음과 같다 |
| 같은 멱등키로 입금 재요청(기존) | 응답 본문 전체가 같다. 이제 `transactionId`·`postedAt`까지 비교한다 |

## 검증

- **재현 → 수정:** 응답 모양을 바꾼 테스트를 먼저 돌려 5개가 실패했다(`$.data.account` 없음). 구현하자 통과했다.
- **`./gradlew check`:** 종료 코드 0. `test` 483개 통과. 실행 전에 다른 Gradle 실행이 없는 것을 확인했다
- **서브 에이전트 검증:**

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음. 값이 null이어도 `from`이 그대로 옮겨 NPE가 나지 않는다. `account`는 `TransactionResult`가 null을 막는다 | — |
| SHOULD IMPROVE | 취소 멱등 재요청 응답, 응답 거래번호로 바로 취소하는 테스트가 없다 | 추가했다 |
| SHOULD IMPROVE | 출금·이체·취소는 응답 칸 일부만 확인한다 / `isEmpty()`는 `""`도 통과한다 | 칸 확인을 넣었고, null은 "키가 있고 값이 null"로 확인한다 |
| SHOULD IMPROVE | 예전 멱등 기록 재생 응답이 문서에 없다(①-a에서 미룬 항목) | 위 "응답 모양"에 적었다 |
| ALTERNATIVE | `@JsonInclude(NON_NULL)`로 null 칸 빼기 / 응답에 거래 종류·금액 넣기 | 칸을 늘 싣는 지금 방식이 `ApiResponse`와 맞다. 종류는 경로가 정한다 |
| DEFER | 인증이 없어 거래번호만 알면 누구나 취소한다. 노출 범위는 거래 내역 조회와 같다 | 인증 레슨 |
| KEEP | API 계층 분리, 재요청 응답의 `postedAt`이 처음과 같음(마이크로초로 잘린 값이 ISO 문자열로 오가도 같다), `Instant`는 UTC | — |

## 바뀐 파일

```
 M ROADMAP.md
 M src/main/java/com/pocketbank/account/AccountApi.java
 M src/main/java/com/pocketbank/account/domain/AccountService.java
 M src/main/java/com/pocketbank/account/domain/IdempotencyStore.java
 M src/main/java/com/pocketbank/channel/api/AccountController.java
 M src/test/java/com/pocketbank/account/AccountApiTest.java
 M src/test/java/com/pocketbank/account/domain/AccountCancelTest.java
 M src/test/java/com/pocketbank/account/domain/AccountConcurrencyTest.java
 M src/test/java/com/pocketbank/account/domain/AccountIdempotencyTest.java
 M src/test/java/com/pocketbank/account/domain/AccountServiceTest.java
 M src/test/java/com/pocketbank/account/domain/IdempotencyStoreConcurrencyTest.java
 M src/test/java/com/pocketbank/account/domain/IdempotencyStoreTest.java
 M src/test/java/com/pocketbank/channel/api/AccountControllerTest.java
?? docs/changes/10-review-fixes-1.md
?? src/main/java/com/pocketbank/account/TransactionResult.java
```

## 남은 작업

②(DB·트랜잭션 타임아웃), ③(동시성 테스트), ④(이력 주석을 문서로 옮기기)

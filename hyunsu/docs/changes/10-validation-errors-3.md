# 레슨 10 · ②-b 계좌번호 입력 검증

- 범위: 경로의 계좌번호 8곳과 이체 받는 계좌번호에 같은 입력 검증. Tomcat이 먼저 막는 요청의 JSON 응답은 ②-c
- 상태: 커밋 전
- 사용자 결정:
  - 계좌번호로 볼 수 없는 값은 400 `INVALID_ACCOUNT_NUMBER`(새 코드), 모양이 맞으면 계정계(DB)가 판단해 없으면 404
  - 신규 발급 규칙은 `domain.AccountNumber`만 관리하고 조회 때 강제하지 않는다(과거·새 형식 계좌가 막히지 않게)
  - 검증은 길이 `@Size(1~20, DB 컬럼 길이)` + 모양 `@Pattern("[0-9]+(?:-[0-9]+)*")`. 이 둘을 복합 제약 `@ValidAccountNumber`로 묶고(`@ReportAsSingleViolation`), payload는 쓰는 곳에서 단다
  - 받는 계좌번호는 `@NotNull`: 누락은 `INVALID_REQUEST`, 빈 문자열·공백·잘못된 모양은 `INVALID_ACCOUNT_NUMBER`
  - 타행 이체는 은행 코드 + 계좌번호, 타행 계좌의 존재 확인은 대외계 연동의 책임(레슨 13, ROADMAP에 기록)
  - 범위 밖: 계좌번호 정규화, 상품별 발급 정책, 타행 연동
- 파일: 운영 5개(새 `ValidAccountNumber`, `AccountController`, `ErrorCode`·`ValidationCode` 한두 줄, `package-info` 공개 타입 목록에 `IdempotencyKey` — 레슨 9에서 빠뜨린 것, 이 묶음과 무관), 테스트 3개(새 `ValidAccountNumberTest`, `AccountControllerErrorTest`, `AccountControllerTest`). 사용자가 리팩터링 범위를 정했다

---

## 재현(확인한 사실)

| 경로의 계좌번호 | 전 | 후 |
|---|---|---|
| `100-0000000000`(지금 형식, 없음) | 404 `ACCOUNT_NOT_FOUND` | 그대로 |
| `100-123`, 13자리 숫자, `3333-01-1234567`(다른 형식) | 404(DB 조회 뒤) | 그대로 — 과거 형식·다른 은행 번호일 수 있어 DB가 판단 |
| `abc`, `100-000000000a`, 아라비아-인도 숫자, 21자 이상, `-`, `--`, `100--1`, `-100`, `100-` | 404(DB 조회 뒤) | **400 `INVALID_ACCOUNT_NUMBER`**, 계정계를 부르지 않음 |
| `100-%00`(NUL), `100-%FF%FE`(깨진 UTF-8) | 400, Tomcat HTML 오류 페이지 | ②-c |

ROADMAP의 걱정("NUL·깨진 UTF-8이 DB까지 가면 500")은 Tomcat이 먼저 막아 일어나지 않았다. 대신 응답이 HTML이다(②-c).

## 설계가 바뀐 과정

1. **처음:** 지금 발급 형식(`100-\\d{10}`)을 계정계 공개 상수로 두고 입구에서 강제했다.
2. **사용자 지적 1:** 과거 형식·새 형식·다른 은행 계좌가 입구에서 막힌다. 유효한 계좌번호를 아는 곳은 발급·저장하는 계정계다 → 형식 상수를 지우고 "계좌번호 모양"만 본다(`[0-9-]{1,20}`).
3. **사용자 지적 2:** `[0-9-]{1,20}`은 하이픈만·연속·앞뒤 하이픈을 받는다 → 길이 `@Size`와 모양 `@Pattern("[0-9]+(?:-[0-9]+)*")`로 나눈다. 최대 길이는 DB 컬럼 정의와 테스트로 묶는다.
4. **사용자 지적 3:** 9곳에 두 제약이 반복된다 → 복합 제약 `@ValidAccountNumber`로 묶는다.

## 복합 제약과 payload

```java
package com.pocketbank.channel.api;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;
import jakarta.validation.ReportAsSingleViolation;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

// 계좌번호 입력 검증(경로 변수 8곳과 이체의 받는 계좌번호에 같은 정책, 레슨 10 사용자 결정)
// 숫자 덩어리를 하이픈 하나로 이은 모양, 1~20자. 아니면 DB 를 보기 전에 거부하고, 모양이 맞으면 계정계(DB)가 판단해 없으면 404 다
// 지금 발급 형식(100- + 10자리)은 강제하지 않는다. 발급 규칙은 계정계(domain.AccountNumber)만 관리한다.
// 강제하면 과거 형식·새 형식 계좌가 입구에서 막히고 형식이 늘 때마다 채널계를 고쳐야 한다
// null 은 거부하지 않는다. 누락은 쓰는 곳의 @NotNull 이 형식 오류(INVALID_REQUEST)로 거부한다
//
// 오류 코드는 쓰는 곳에서 단다: @ValidAccountNumber(payload = InvalidAccountNumber.class)
// 함정: 기본값으로 박아 둘 수 없다. 제약의 payload 기본값은 빈 배열이어야 하고(어기면 HV000075 로 모든 요청이 500),
// 안쪽 @Size·@Pattern 은 바깥의 payload 를 물려받는다(확인: ValidAccountNumberTest)
// @ReportAsSingleViolation: 길이와 모양을 함께 어겨도 위반 하나로, 이 제약 이름으로 보고된다
@Size(min = 1, max = ValidAccountNumber.MAX_LENGTH)
@Pattern(regexp = ValidAccountNumber.PATTERN)
@ReportAsSingleViolation
@Constraint(validatedBy = {})
@Target({ElementType.METHOD, ElementType.FIELD, ElementType.PARAMETER, ElementType.ANNOTATION_TYPE})
@Retention(RetentionPolicy.RUNTIME)
@interface ValidAccountNumber {

    // accounts.account_number 컬럼 길이(V1)와 같아야 한다(AccountControllerTest 가 DB 정의와 비교)
    int MAX_LENGTH = 20;

    String PATTERN = "[0-9]+(?:-[0-9]+)*";

    String message() default "invalid account number";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
```

쓰는 곳: `@PathVariable @ValidAccountNumber(payload = InvalidAccountNumber.class) String accountNumber`(8곳), `@NotNull @ValidAccountNumber(payload = InvalidAccountNumber.class) String toAccountNumber`.

- **payload를 쓰는 곳에서 다는 이유(재현 두 번):** 처음에 복합 제약의 payload 기본값을 `InvalidAccountNumber`로 두자 **모든 요청이 500**(`HV000075: payload default value is not the empty array`). 기본값을 비우고 안쪽 `@Pattern`에 payload를 달자 코드가 `INVALID_REQUEST`로 나왔다 — 위반 descriptor를 찍어 보니 `Pattern`인데 payload가 비어 있었다. Bean Validation은 **안쪽 제약이 바깥의 groups·payload를 물려받는다.** 그래서 기본값은 빈 배열, 코드는 쓰는 곳에서 단다(안쪽도 그 값을 물려받는다 — `ValidAccountNumberTest`가 확인).
- **`@ReportAsSingleViolation`:** 빈 값처럼 길이와 모양을 함께 어겨도 위반 하나로, 복합 제약 이름으로 보고된다. 빼면 단위 테스트 10개가 실패한다(변이).
- **null:** 안쪽 `@Size`·`@Pattern`이 null을 통과시켜 이 제약은 거부하지 않는다. 누락은 쓰는 곳의 `@NotNull`이 형식 오류로 거부한다.
- **최대 길이 = DB 컬럼 길이:** 입구가 더 길게 받으면 DB 오류(500), 더 짧게 받으면 저장된 계좌가 입구에서 막힌다. `information_schema`의 컬럼 길이와 `ValidAccountNumber.MAX_LENGTH`를 비교하는 테스트.
- `@Pattern`은 문자열 전체를 비교하고(`Matcher.matches()`), `[0-9]`는 ASCII 숫자만이라 아라비아-인도 숫자는 거부된다.

| 다른 방식 | 판단 |
|---|---|
| 지금 발급 형식을 입구에서 강제(처음 구현) | 과거·새 형식, 다른 은행 계좌가 막힌다 |
| 계정계에 허용 형식 목록을 두고 채널계가 검사 | 형식이 늘 때마다 목록을 고치고, 다른 은행 번호는 따로 다뤄야 한다 |
| 입구 검사 없이 모두 DB가 판단 | 쓰레기 값도 DB 조회까지 가고 입력 오류와 없는 계좌를 구분하지 못한다 |
| `ValidationCode`가 payload 대신 위반한 어노테이션 종류로 코드를 고르기 | 쓰는 곳에 payload를 안 적어도 되지만 코드를 정하는 방법이 둘이 된다 |
| 메시지를 `{…message}` 키로 | 응답은 `ErrorCode` 문구를 써서 지금은 영향이 없다 |

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/package-info.java b/hyunsu/src/main/java/com/pocketbank/account/package-info.java
index 031a87c..9b06f25 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/package-info.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/package-info.java
@@ -2,7 +2,7 @@
  * 계정계 (account) — 계좌 · 잔액 · 원장. 돈의 "정답"을 가진 모듈.
  *
  * <ul>
- *   <li>이 패키지 바로 아래(루트)의 public 타입만 다른 모듈에 공개된다 (AccountApi, AccountResult, AccountStatus, TransactionPage)
+ *   <li>이 패키지 바로 아래(루트)의 public 타입만 다른 모듈에 공개된다 (AccountApi, AccountResult, AccountStatus, TransactionPage, IdempotencyKey)
  *   <li>다른 모듈은 계정계에 일을 시킬 때 정문인 AccountApi 만 쓴다
  *   <li>하위 패키지(domain 등)는 모듈 내부. 다른 모듈이 직접 쓰면 ModularityTest 가 실패한다
  *   <li>다른 모듈(channel · external)에 의존하지 않는다. 계정계는 누가 부르는지 몰라야 한다
diff --git a/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java b/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
index 4904da2..2081666 100644
--- a/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
+++ b/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
@@ -6,6 +6,7 @@ import com.pocketbank.account.AccountStatus;
 import com.pocketbank.account.IdempotencyKey;
 import com.pocketbank.account.TransactionPage;
 import com.pocketbank.shared.ApiResponse;
+import com.pocketbank.shared.ValidationCode.InvalidAccountNumber;
 import com.pocketbank.shared.ValidationCode.InvalidAmount;
 import com.pocketbank.shared.ValidationCode.InvalidOwnerName;
 import jakarta.validation.Valid;
@@ -58,7 +59,7 @@ class AccountController {
     @PostMapping("/{accountNumber}/deposits")
     ApiResponse<AccountResponse> deposit(
             @RequestHeader(IDEMPOTENCY_KEY) @Pattern(regexp = IDEMPOTENCY_KEY_FORMAT) String idempotencyKey,
-            @PathVariable String accountNumber,
+            @PathVariable @ValidAccountNumber(payload = InvalidAccountNumber.class) String accountNumber,
             @Valid @RequestBody DepositRequest request) {
         return ApiResponse.success(AccountResponse.from(
                 accountApi.deposit(new IdempotencyKey(idempotencyKey), accountNumber, request.amount())));
@@ -68,7 +69,7 @@ class AccountController {
     @PostMapping("/{accountNumber}/withdrawals")
     ApiResponse<AccountResponse> withdraw(
             @RequestHeader(IDEMPOTENCY_KEY) @Pattern(regexp = IDEMPOTENCY_KEY_FORMAT) String idempotencyKey,
-            @PathVariable String accountNumber,
+            @PathVariable @ValidAccountNumber(payload = InvalidAccountNumber.class) String accountNumber,
             @Valid @RequestBody WithdrawalRequest request) {
         return ApiResponse.success(AccountResponse.from(
                 accountApi.withdraw(new IdempotencyKey(idempotencyKey), accountNumber, request.amount())));
@@ -79,7 +80,7 @@ class AccountController {
     @PostMapping("/{accountNumber}/transfers")
     ApiResponse<AccountResponse> transfer(
             @RequestHeader(IDEMPOTENCY_KEY) @Pattern(regexp = IDEMPOTENCY_KEY_FORMAT) String idempotencyKey,
-            @PathVariable String accountNumber,
+            @PathVariable @ValidAccountNumber(payload = InvalidAccountNumber.class) String accountNumber,
             @Valid @RequestBody TransferRequest request) {
         return ApiResponse.success(AccountResponse.from(accountApi.transfer(
                 new IdempotencyKey(idempotencyKey), accountNumber, request.toAccountNumber(), request.amount())));
@@ -89,17 +90,20 @@ class AccountController {
     // DELETE /accounts/{no} 는 계좌 행을 지우는 것으로 읽히는데 해지는 원장을 남긴다
     // 인증이 없어 계좌번호만 알면 누구나 정지·해지한다. 실제로는 정지는 은행 직원·사고 신고, 해지는 본인 인증 뒤에 한다(레슨 22)
     @PostMapping("/{accountNumber}/suspend")
-    ApiResponse<AccountResponse> suspend(@PathVariable String accountNumber) {
+    ApiResponse<AccountResponse> suspend(
+            @PathVariable @ValidAccountNumber(payload = InvalidAccountNumber.class) String accountNumber) {
         return ApiResponse.success(AccountResponse.from(accountApi.suspend(accountNumber)));
     }
 
     @PostMapping("/{accountNumber}/reactivate")
-    ApiResponse<AccountResponse> reactivate(@PathVariable String accountNumber) {
+    ApiResponse<AccountResponse> reactivate(
+            @PathVariable @ValidAccountNumber(payload = InvalidAccountNumber.class) String accountNumber) {
         return ApiResponse.success(AccountResponse.from(accountApi.reactivate(accountNumber)));
     }
 
     @PostMapping("/{accountNumber}/close")
-    ApiResponse<AccountResponse> close(@PathVariable String accountNumber) {
+    ApiResponse<AccountResponse> close(
+            @PathVariable @ValidAccountNumber(payload = InvalidAccountNumber.class) String accountNumber) {
         return ApiResponse.success(AccountResponse.from(accountApi.close(accountNumber)));
     }
 
@@ -110,7 +114,7 @@ class AccountController {
     @PostMapping("/{accountNumber}/transactions/{transactionId}/cancel")
     ApiResponse<AccountResponse> cancel(
             @RequestHeader(IDEMPOTENCY_KEY) @Pattern(regexp = IDEMPOTENCY_KEY_FORMAT) String idempotencyKey,
-            @PathVariable String accountNumber,
+            @PathVariable @ValidAccountNumber(payload = InvalidAccountNumber.class) String accountNumber,
             @PathVariable UUID transactionId) {
         return ApiResponse.success(AccountResponse.from(
                 accountApi.cancel(new IdempotencyKey(idempotencyKey), accountNumber, transactionId)));
@@ -121,7 +125,7 @@ class AccountController {
     // 인증이 없어 계좌번호만 알면 누구나 내역을 본다(레슨 22)
     @GetMapping("/{accountNumber}/transactions")
     ApiResponse<TransactionsResponse> transactions(
-            @PathVariable String accountNumber,
+            @PathVariable @ValidAccountNumber(payload = InvalidAccountNumber.class) String accountNumber,
             @RequestParam(required = false) String cursor,
             @RequestParam(defaultValue = "20") @Min(1) @Max(TransactionPage.MAX_SIZE) int size) {
         Long lineId = cursor == null ? null : cursorCodec.decode(accountNumber, cursor);
@@ -148,7 +152,8 @@ class AccountController {
             BigDecimal amount) {}
 
     record TransferRequest(
-            @NotBlank String toAccountNumber,
+            @NotNull @ValidAccountNumber(payload = InvalidAccountNumber.class)
+            String toAccountNumber,
 
             @NotNull @Positive(payload = InvalidAmount.class)
             BigDecimal amount) {}
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java b/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
index 1b15b49..600c704 100644
--- a/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
@@ -11,6 +11,8 @@ public enum ErrorCode {
     INVALID_AMOUNT(HttpStatus.BAD_REQUEST, "금액을 확인해 주세요"),
     INVALID_CURSOR(HttpStatus.BAD_REQUEST, "거래 내역을 처음부터 다시 조회해 주세요"),
     SAME_ACCOUNT_TRANSFER(HttpStatus.BAD_REQUEST, "같은 계좌로는 이체할 수 없습니다"),
+    // 계좌번호로 볼 수 없는 값(규칙: channel.api.ValidAccountNumber)
+    INVALID_ACCOUNT_NUMBER(HttpStatus.BAD_REQUEST, "계좌번호 형식을 확인해 주세요"),
     ACCOUNT_NOT_FOUND(HttpStatus.NOT_FOUND, "계좌를 찾을 수 없습니다"),
     // 다른 계좌의 거래도 이 코드다. 남의 거래가 있는지 알려 주지 않는다
     TRANSACTION_NOT_FOUND(HttpStatus.NOT_FOUND, "거래를 찾을 수 없습니다"),
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/ValidationCode.java b/hyunsu/src/main/java/com/pocketbank/shared/ValidationCode.java
index 8807f53..7533c7b 100644
--- a/hyunsu/src/main/java/com/pocketbank/shared/ValidationCode.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/ValidationCode.java
@@ -16,6 +16,8 @@ public final class ValidationCode {
 
     public interface InvalidOwnerName extends Payload {}
 
+    public interface InvalidAccountNumber extends Payload {}
+
     static ErrorCode of(ConstraintViolation<?> violation) {
         Set<Class<? extends Payload>> payload =
                 violation.getConstraintDescriptor().getPayload();
@@ -25,6 +27,9 @@ public final class ValidationCode {
         if (payload.contains(InvalidOwnerName.class)) {
             return ErrorCode.INVALID_OWNER_NAME;
         }
+        if (payload.contains(InvalidAccountNumber.class)) {
+            return ErrorCode.INVALID_ACCOUNT_NUMBER;
+        }
         return ErrorCode.INVALID_REQUEST;
     }
 
```

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `ValidAccountNumberTest` (새, Validator 직접) | 통과하는 값(지금 형식, 1자, `3333-01-1234567`, 20자) / null은 통과 / 잘못된 값 10종은 위반이 **하나**이고 descriptor가 `ValidAccountNumber`, payload가 `InvalidAccountNumber`, 안쪽 제약도 같은 payload(상속) |
| `AccountControllerErrorTest` (MVC 슬라이스) | 계좌번호를 받는 8개 경로 모두 잘못된 번호 → 400 `INVALID_ACCOUNT_NUMBER` + `verifyNoInteractions(accountApi)`(계정계 미호출) / 받는 계좌번호 누락·null → `INVALID_REQUEST`, 빈 문자열·공백·`abc` → `INVALID_ACCOUNT_NUMBER`, 계정계 미호출 |
| `AccountControllerTest` | 지금 발급 형식과 다른 실제 계좌(`3333-01-1234567`, SQL로 넣고 커밋)로 입금·출금·양방향 이체·내역이 HTTP로 정상 처리 / 잘못된 번호 9종 × 모든 경로 400 / 모양이 맞으면 DB가 판단해 404 / 받는 계좌번호 빈 값·공백·`abc`·연속 하이픈·21자 → 400, 이체 안 함 / 최대 길이 = DB 컬럼 길이 |

## 검증

- **재현 → 수정:** 잘못된 번호가 DB 조회 뒤 404 → 400 `INVALID_ACCOUNT_NUMBER`(계정계 미호출). 복합 제약 기본값 payload → 500(HV000075), 안쪽 payload → 상속으로 사라짐
- **변이:** 모양을 `[0-9-]+`로 → 하이픈 테스트 6개 실패 / `@ReportAsSingleViolation` 제거 → 단위 테스트 10개 실패 / 취소 경로의 payload 제거 → 슬라이스 테스트(취소) 실패 → 모두 되돌림
- **`./gradlew check --rerun-tasks`:** 종료 코드 0, 테스트 437개 통과

| 구분 | 내용 | 처리 |
|---|---|---|
| 사용자 지적 | 위 "설계가 바뀐 과정" 1~4 | 반영 |
| MUST FIX | 없음 | — |
| SHOULD IMPROVE | ROADMAP 레슨 10의 "레슨 4에서 넘어온 것"에 발급 형식 검증이 그대로 남음 | ②-b 처리·②-c로 고침 |
| SHOULD IMPROVE | null 정책·"없는 계좌는 404"·모양 설명·타행 계획이 여러 곳에 겹침 | 규칙은 `ValidAccountNumber` 한 곳, 타행 계획은 ROADMAP 레슨 13 |
| SHOULD IMPROVE | `package-info` 변경은 이 묶음과 무관 | 위 파일 목록에 따로 적음 |
| DEFER | 다른 패키지에 계좌번호를 받는 컨트롤러가 생기면 어노테이션을 공개하거나 옮긴다 / 다른 형식 계좌번호가 고정값이라 정리에 실패한 채 컨테이너를 다시 쓰면 UNIQUE 위반(지금은 `deleteAll`이 남은 계좌를 검사) | 이후 |
| KEEP | `@Target`(record 접근자 `toAccountNumber()`는 Hibernate Validator가 getter로 보지 않아 위반이 두 번 나지 않음 — 단위 테스트의 "하나"가 확인), 섞이면 `INVALID_REQUEST` | — |

## 바뀐 파일

```
 M ROADMAP.md
 M docs/changes/10-validation-errors.md
 M src/main/java/com/pocketbank/account/package-info.java
 M src/main/java/com/pocketbank/channel/api/AccountController.java
 M src/main/java/com/pocketbank/shared/ErrorCode.java
 M src/main/java/com/pocketbank/shared/ValidationCode.java
 M src/test/java/com/pocketbank/channel/api/AccountControllerErrorTest.java
 M src/test/java/com/pocketbank/channel/api/AccountControllerTest.java
?? docs/changes/10-validation-errors-3.md
?? src/main/java/com/pocketbank/channel/api/ValidAccountNumber.java
?? src/test/java/com/pocketbank/channel/api/ValidAccountNumberTest.java
 M ROADMAP.md
 M docs/changes/10-validation-errors.md
```

## 남은 작업

②-c Tomcat이 먼저 막는 요청(NUL·깨진 UTF-8)도 `ApiResponse` JSON → ③ traceId + 거부 사유 로그 → ④ Sentry

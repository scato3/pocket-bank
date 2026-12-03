# 레슨 10 · 덜어내기 ⓒ `RejectReason`·`ValidationCode` 제거

- 범위:
  - 엔티티 거부 사유를 로그에만 남기던 `RejectReason`과, 요청 검증 제약을 payload 인터페이스로 오류 코드에 잇던 `ValidationCode`를 지운다
  - 대신 제약의 message에 오류 코드 이름을 단다
  - 조사(`10-repetition-survey.md`)에서 나온 운영 2건도 함께 처리한다
- 상태: 커밋 전
- 사용자 결정:
  - 외부 비판("로그 한 줄에 사유를 남기려고 센티널·생성자 둘·런타임 검사가 붙었다. `@NotNull`을 지우면 안 된다는 주석 자체가 설계가 꼬였다는 뜻")을 받아들인다
  - 코드 연결은 "message에 코드 이름" 방식으로 한다(응답 코드는 그대로)
- 파일:
  - 운영: `RejectReason`·`ValidationCode` 삭제, `BusinessException`, `AccountEntity`, `ValidAccountNumber`, `AccountController`, `GlobalExceptionHandler`
  - 테스트: `BusinessExceptionTest`, `ValidAccountNumberTest`, `AccountControllerTest`
  - 대부분 지우는 변경이다

---

## 판단

- **규칙 하나로 정리:** 필드가 빠지면 요청 단계에서 `INVALID_REQUEST`로 거부하고, 값이 업무 규칙에 어긋나면 엔티티가 거부한다.
  - 예금주 이름은 요청 단계에 `@NotNull`만 남는다. 공백·길이·숨은 문자는 엔티티 한 곳에서 거부한다.
  - 금액 0 이하는 엔티티 규칙과 같아서, DB를 보기 전에 거르려고 `@Positive`를 남긴다.
- **코드 연결:** 제약의 message가 `ErrorCode` 이름이면 그 코드, 아니면(`@NotNull` 기본 message 등) `INVALID_REQUEST`다.
  - `@ValidAccountNumber`는 기본 message가 `INVALID_ACCOUNT_NUMBER`다. 쓰는 곳에서 `payload = ...`를 9번 반복하던 것이 사라졌다. payload 기본값은 박을 수 없었지만(HV000075) message 기본값은 박을 수 있다.
  - 응답 문구는 언제나 `ErrorCode.message()`다. 위반 message는 코드를 고르는 데만 쓰고 응답에 싣지 않는다.
- **로그:** 업무 오류 로그에는 `code=`만 남는다. "0이라서인지 소수라서인지"는 구분하지 않는다. 운영에서 필요해지면 그때 다시 넣는다.
- **버그 수정:** 컨트롤러 `@Size(max = 50)`는 글자를 UTF-16 단위로 셌다. 그래서 DB·엔티티 기준(code point)으로는 허용되는 이모지 50자 이름이 400이 됐다. `@Size`가 사라지며 함께 고쳐졌다.

## 파일별 변경

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java
index 8c0aa44..fb10d59 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java
@@ -3,7 +3,6 @@ package com.pocketbank.account.domain;
 import com.pocketbank.account.AccountStatus;
 import com.pocketbank.shared.BusinessException;
 import com.pocketbank.shared.ErrorCode;
-import com.pocketbank.shared.RejectReason;
 import jakarta.persistence.Column;
 import jakarta.persistence.Entity;
 import jakarta.persistence.EnumType;
@@ -64,26 +63,26 @@ class AccountEntity {
         return account;
     }
 
-    // 고객 입력이라 거부는 업무 오류(400 INVALID_OWNER_NAME)다. 채널계 검증과 별개로 여기서도 지킨다
+    // 고객 입력이라 거부는 업무 오류(400 INVALID_OWNER_NAME)다. 채널계는 누락만 보고 나머지 규칙은 여기 한 곳에 둔다
     // 공백만 있는 문자열은 DB 의 NOT NULL 로 못 막는다
     private static String normalizeOwnerName(String ownerName) {
         if (ownerName == null) {
-            throw new BusinessException(RejectReason.OWNER_NAME_MISSING);
+            throw new BusinessException(ErrorCode.INVALID_OWNER_NAME);
         }
         // 앞뒤 공백·줄바꿈·탭은 지운다(복사·붙여넣기로 흔히 붙는다). 그 뒤 가운데 남은 숨은 문자는 거부한다
         String trimmed = stripUnicodeSpaces(ownerName);
         if (trimmed.isEmpty()) {
-            throw new BusinessException(RejectReason.OWNER_NAME_BLANK);
+            throw new BusinessException(ErrorCode.INVALID_OWNER_NAME);
         }
         // 제어 문자(NUL 등)는 PostgreSQL 이 저장을 거부해 500 이 되고, 서식 문자(폭 없는 공백, ZWJ 등)·
         // 줄·문단 구분자·짝 없는 서로게이트는 보이지 않거나 깨진 글자로 저장된다
         // 서식 문자를 모두 거부하므로 ZWNJ 가 들어간 페르시아어 이름, 가족 이모지 시퀀스도 거부된다(의도한 결정)
         if (trimmed.codePoints().anyMatch(AccountEntity::isForbiddenChar)) {
-            throw new BusinessException(RejectReason.OWNER_NAME_FORBIDDEN_CHARACTER);
+            throw new BusinessException(ErrorCode.INVALID_OWNER_NAME);
         }
         // length() 는 이모지·확장 한자를 2로 센다. VARCHAR 와 같은 글자 수 기준으로 센다
         if (trimmed.codePointCount(0, trimmed.length()) > OWNER_NAME_MAX_LENGTH) {
-            throw new BusinessException(RejectReason.OWNER_NAME_TOO_LONG);
+            throw new BusinessException(ErrorCode.INVALID_OWNER_NAME);
         }
         return trimmed;
     }
@@ -203,16 +202,16 @@ class AccountEntity {
     // deposit·withdraw 는 이 값을 돌려준다. 원장에는 이 값을 적어 잔액과 원장이 같은 금액을 쓰게 한다
     private static BigDecimal requireWholeWon(BigDecimal amount) {
         if (amount == null || amount.signum() <= 0) {
-            throw new BusinessException(RejectReason.AMOUNT_NOT_POSITIVE);
+            throw new BusinessException(ErrorCode.INVALID_AMOUNT);
         }
         // setScale 보다 먼저 본다. 지수가 큰 값은 setScale 이 10 의 거듭제곱을 실제로 계산한다
         // (확인: 1E+2147483647 은 ArithmeticException, 1E+100000000 은 약 33초). compareTo 는 바로 끝난다
         if (amount.compareTo(MAX_BALANCE) > 0) {
-            throw new BusinessException(RejectReason.AMOUNT_OVER_MAXIMUM);
+            throw new BusinessException(ErrorCode.INVALID_AMOUNT);
         }
         BigDecimal stripped = amount.stripTrailingZeros();
         if (stripped.scale() > 0) {
-            throw new BusinessException(RejectReason.AMOUNT_HAS_FRACTION);
+            throw new BusinessException(ErrorCode.INVALID_AMOUNT);
         }
         return stripped.setScale(0);
     }
diff --git a/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java b/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
index bae66ea..c7bcd90 100644
--- a/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
+++ b/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
@@ -7,17 +7,12 @@ import com.pocketbank.account.IdempotencyKey;
 import com.pocketbank.account.TransactionPage;
 import com.pocketbank.account.TransactionResult;
 import com.pocketbank.shared.ApiResponse;
-import com.pocketbank.shared.ValidationCode.InvalidAccountNumber;
-import com.pocketbank.shared.ValidationCode.InvalidAmount;
-import com.pocketbank.shared.ValidationCode.InvalidOwnerName;
 import jakarta.validation.Valid;
 import jakarta.validation.constraints.Max;
 import jakarta.validation.constraints.Min;
-import jakarta.validation.constraints.NotBlank;
 import jakarta.validation.constraints.NotNull;
 import jakarta.validation.constraints.Pattern;
 import jakarta.validation.constraints.Positive;
-import jakarta.validation.constraints.Size;
 import java.math.BigDecimal;
 import java.time.Instant;
 import java.util.List;
@@ -60,7 +55,7 @@ class AccountController {
     @PostMapping("/{accountNumber}/deposits")
     ApiResponse<TransactionResponse> deposit(
             @RequestHeader(IDEMPOTENCY_KEY) @Pattern(regexp = IDEMPOTENCY_KEY_FORMAT) String idempotencyKey,
-            @PathVariable @ValidAccountNumber(payload = InvalidAccountNumber.class) String accountNumber,
+            @PathVariable @ValidAccountNumber String accountNumber,
             @Valid @RequestBody DepositRequest request) {
         return ApiResponse.success(TransactionResponse.from(
                 accountApi.deposit(new IdempotencyKey(idempotencyKey), accountNumber, request.amount())));
@@ -70,7 +65,7 @@ class AccountController {
     @PostMapping("/{accountNumber}/withdrawals")
     ApiResponse<TransactionResponse> withdraw(
             @RequestHeader(IDEMPOTENCY_KEY) @Pattern(regexp = IDEMPOTENCY_KEY_FORMAT) String idempotencyKey,
-            @PathVariable @ValidAccountNumber(payload = InvalidAccountNumber.class) String accountNumber,
+            @PathVariable @ValidAccountNumber String accountNumber,
             @Valid @RequestBody WithdrawalRequest request) {
         return ApiResponse.success(TransactionResponse.from(
                 accountApi.withdraw(new IdempotencyKey(idempotencyKey), accountNumber, request.amount())));
@@ -81,7 +76,7 @@ class AccountController {
     @PostMapping("/{accountNumber}/transfers")
     ApiResponse<TransactionResponse> transfer(
             @RequestHeader(IDEMPOTENCY_KEY) @Pattern(regexp = IDEMPOTENCY_KEY_FORMAT) String idempotencyKey,
-            @PathVariable @ValidAccountNumber(payload = InvalidAccountNumber.class) String accountNumber,
+            @PathVariable @ValidAccountNumber String accountNumber,
             @Valid @RequestBody TransferRequest request) {
         return ApiResponse.success(TransactionResponse.from(accountApi.transfer(
                 new IdempotencyKey(idempotencyKey), accountNumber, request.toAccountNumber(), request.amount())));
@@ -91,20 +86,17 @@ class AccountController {
     // DELETE /accounts/{no} 는 계좌 행을 지우는 것으로 읽히는데 해지는 원장을 남긴다
     // 인증이 없어 계좌번호만 알면 누구나 정지·해지한다. 실제로는 정지는 은행 직원·사고 신고, 해지는 본인 인증 뒤에 한다(레슨 22)
     @PostMapping("/{accountNumber}/suspend")
-    ApiResponse<AccountResponse> suspend(
-            @PathVariable @ValidAccountNumber(payload = InvalidAccountNumber.class) String accountNumber) {
+    ApiResponse<AccountResponse> suspend(@PathVariable @ValidAccountNumber String accountNumber) {
         return ApiResponse.success(AccountResponse.from(accountApi.suspend(accountNumber)));
     }
 
     @PostMapping("/{accountNumber}/reactivate")
-    ApiResponse<AccountResponse> reactivate(
-            @PathVariable @ValidAccountNumber(payload = InvalidAccountNumber.class) String accountNumber) {
+    ApiResponse<AccountResponse> reactivate(@PathVariable @ValidAccountNumber String accountNumber) {
         return ApiResponse.success(AccountResponse.from(accountApi.reactivate(accountNumber)));
     }
 
     @PostMapping("/{accountNumber}/close")
-    ApiResponse<AccountResponse> close(
-            @PathVariable @ValidAccountNumber(payload = InvalidAccountNumber.class) String accountNumber) {
+    ApiResponse<AccountResponse> close(@PathVariable @ValidAccountNumber String accountNumber) {
         return ApiResponse.success(AccountResponse.from(accountApi.close(accountNumber)));
     }
 
@@ -115,7 +107,7 @@ class AccountController {
     @PostMapping("/{accountNumber}/transactions/{transactionId}/cancel")
     ApiResponse<TransactionResponse> cancel(
             @RequestHeader(IDEMPOTENCY_KEY) @Pattern(regexp = IDEMPOTENCY_KEY_FORMAT) String idempotencyKey,
-            @PathVariable @ValidAccountNumber(payload = InvalidAccountNumber.class) String accountNumber,
+            @PathVariable @ValidAccountNumber String accountNumber,
             @PathVariable UUID transactionId) {
         return ApiResponse.success(TransactionResponse.from(
                 accountApi.cancel(new IdempotencyKey(idempotencyKey), accountNumber, transactionId)));
@@ -126,7 +118,7 @@ class AccountController {
     // 인증이 없어 계좌번호만 알면 누구나 내역을 본다(레슨 22)
     @GetMapping("/{accountNumber}/transactions")
     ApiResponse<TransactionsResponse> transactions(
-            @PathVariable @ValidAccountNumber(payload = InvalidAccountNumber.class) String accountNumber,
+            @PathVariable @ValidAccountNumber String accountNumber,
             @RequestParam(required = false) String cursor,
             @RequestParam(defaultValue = "20") @Min(1) @Max(TransactionPage.MAX_SIZE) int size) {
         Long lineId = cursor == null ? null : cursorCodec.decode(accountNumber, cursor);
@@ -135,29 +127,22 @@ class AccountController {
         return ApiResponse.success(TransactionsResponse.from(page, nextCursor));
     }
 
-    // 이름이 없으면 형식 오류, 비었거나 길면 엔티티의 숨은 문자 거부와 같은 INVALID_OWNER_NAME 이다(ValidationCode)
-    // @NotNull 은 @NotBlank 와 겹쳐 보여도 지우지 않는다. 빠진 값이 둘을 함께 위반해야 형식 오류(INVALID_REQUEST)가 된다
-    record OpenAccountRequest(
-            @NotNull @NotBlank(payload = InvalidOwnerName.class) @Size(max = 50, payload = InvalidOwnerName.class)
-            String ownerName) {}
+    // 빠진 값만 형식 오류(INVALID_REQUEST)로 여기서 거부한다. 공백·길이·숨은 문자는 계정계 엔티티 규칙이 거부한다(INVALID_OWNER_NAME)
+    record OpenAccountRequest(@NotNull String ownerName) {}
 
     // 아래 요청 모두 소수·최댓값은 계정계 엔티티 규칙이 거부한다(INVALID_AMOUNT). 여기서 같은 규칙을 다시 쓰지 않는다
-    // 0 이하는 여기서 거부하지만 코드는 엔티티와 같은 INVALID_AMOUNT 다(ValidationCode)
+    // 0 이하는 DB 를 보기 전에 여기서 거부하고, 코드는 엔티티와 같게 제약의 message 에 코드 이름을 단다
     // 입금·출금은 모양이 같아도 따로 둔다. 한쪽에 필드를 더할 때 다른 API 계약이 함께 바뀌지 않는다
     record DepositRequest(
-            @NotNull @Positive(payload = InvalidAmount.class)
-            BigDecimal amount) {}
+            @NotNull @Positive(message = "INVALID_AMOUNT") BigDecimal amount) {}
 
     record WithdrawalRequest(
-            @NotNull @Positive(payload = InvalidAmount.class)
-            BigDecimal amount) {}
+            @NotNull @Positive(message = "INVALID_AMOUNT") BigDecimal amount) {}
 
     record TransferRequest(
-            @NotNull @ValidAccountNumber(payload = InvalidAccountNumber.class)
-            String toAccountNumber,
+            @NotNull @ValidAccountNumber String toAccountNumber,
 
-            @NotNull @Positive(payload = InvalidAmount.class)
-            BigDecimal amount) {}
+            @NotNull @Positive(message = "INVALID_AMOUNT") BigDecimal amount) {}
 
     // 계정계 결과를 그대로 내보내지 않고 API 전용 형식으로 옮긴다. 계정계 결과가 바뀌어도 API 응답은 따로 관리한다
     // enum 도 API 전용을 둔다. 계정계 enum 을 그대로 실으면 계정계에서 상수 이름을 바꿀 때 JSON 값이 함께 바뀐다
diff --git a/hyunsu/src/main/java/com/pocketbank/channel/api/ValidAccountNumber.java b/hyunsu/src/main/java/com/pocketbank/channel/api/ValidAccountNumber.java
index ca04599..4cfdbab 100644
--- a/hyunsu/src/main/java/com/pocketbank/channel/api/ValidAccountNumber.java
+++ b/hyunsu/src/main/java/com/pocketbank/channel/api/ValidAccountNumber.java
@@ -10,16 +10,12 @@ import java.lang.annotation.Retention;
 import java.lang.annotation.RetentionPolicy;
 import java.lang.annotation.Target;
 
-// 계좌번호 입력 검증(경로 변수 8곳과 이체의 받는 계좌번호에 같은 정책, 레슨 10 사용자 결정)
+// 계좌번호 입력 검증(경로 변수 8곳과 이체의 받는 계좌번호에 같은 정책)
 // 숫자 덩어리를 하이픈 하나로 이은 모양, 1~20자. 아니면 DB 를 보기 전에 거부하고, 모양이 맞으면 계정계(DB)가 판단해 없으면 404 다
 // 지금 발급 형식(100- + 10자리)은 강제하지 않는다. 발급 규칙은 계정계(domain.AccountNumber)만 관리한다.
 // 강제하면 과거 형식·새 형식 계좌가 입구에서 막히고 형식이 늘 때마다 채널계를 고쳐야 한다
 // null 은 거부하지 않는다. 누락은 쓰는 곳의 @NotNull 이 형식 오류(INVALID_REQUEST)로 거부한다
-//
-// 오류 코드는 쓰는 곳에서 단다: @ValidAccountNumber(payload = InvalidAccountNumber.class)
-// 함정: 기본값으로 박아 둘 수 없다. 제약의 payload 기본값은 빈 배열이어야 하고(어기면 HV000075 로 모든 요청이 500),
-// 안쪽 @Size·@Pattern 은 바깥의 payload 를 물려받는다(확인: ValidAccountNumberTest)
-// @ReportAsSingleViolation: 길이와 모양을 함께 어겨도 위반 하나로, 이 제약 이름으로 보고된다
+// @ReportAsSingleViolation: 길이와 모양을 함께 어겨도 위반 하나로, 이 제약의 message(오류 코드 이름)로 보고된다
 @Size(min = 1, max = ValidAccountNumber.MAX_LENGTH)
 @Pattern(regexp = ValidAccountNumber.PATTERN)
 @ReportAsSingleViolation
@@ -33,7 +29,7 @@ import java.lang.annotation.Target;
 
     String PATTERN = "[0-9]+(?:-[0-9]+)*";
 
-    String message() default "invalid account number";
+    String message() default "INVALID_ACCOUNT_NUMBER";
 
     Class<?>[] groups() default {};
 
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/BusinessException.java b/hyunsu/src/main/java/com/pocketbank/shared/BusinessException.java
index cc85eba..d4b17b2 100644
--- a/hyunsu/src/main/java/com/pocketbank/shared/BusinessException.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/BusinessException.java
@@ -1,44 +1,21 @@
 package com.pocketbank.shared;
 
-import java.util.Objects;
-
 // 업무 규칙이 거부한 요청(계좌 없음, 잔액 부족 등). 클라이언트가 고칠 수 있는 4xx 만 담는다
 // RuntimeException 이어야 @Transactional 이 롤백한다. checked 예외는 기본적으로 롤백되지 않아 잔액만 바뀐 채 커밋될 수 있다
 public class BusinessException extends RuntimeException {
 
     private final ErrorCode errorCode;
-    private final RejectReason reason;
 
     public BusinessException(ErrorCode errorCode) {
-        this(errorCode, RejectReason.UNSPECIFIED);
-    }
-
-    public BusinessException(RejectReason reason) {
-        this(codeOf(reason), reason);
-    }
-
-    private BusinessException(ErrorCode errorCode, RejectReason reason) {
         super(errorCode.message());
         // 5xx 는 서버 장애라 예상 못 한 오류 처리기(ERROR 로그 + traceId)로 가야 한다
         if (!errorCode.status().is4xxClientError()) {
             throw new IllegalArgumentException("business error must be 4xx: " + errorCode);
         }
         this.errorCode = errorCode;
-        this.reason = reason;
-    }
-
-    private static ErrorCode codeOf(RejectReason reason) {
-        if (Objects.requireNonNull(reason) == RejectReason.UNSPECIFIED) {
-            throw new IllegalArgumentException("use BusinessException(ErrorCode) when there is no reason");
-        }
-        return reason.errorCode();
     }
 
     public ErrorCode errorCode() {
         return errorCode;
     }
-
-    public RejectReason reason() {
-        return reason;
-    }
 }
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java b/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
index 050d71c..5a8355f 100644
--- a/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
@@ -3,9 +3,11 @@ package com.pocketbank.shared;
 import jakarta.validation.ConstraintViolation;
 import java.sql.SQLException;
 import java.util.ArrayList;
+import java.util.Arrays;
 import java.util.List;
 import java.util.Map;
 import java.util.Objects;
+import java.util.Set;
 import java.util.UUID;
 import org.slf4j.Logger;
 import org.slf4j.LoggerFactory;
@@ -43,8 +45,8 @@ class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
     // 없으면 아래 Exception 처리기로 떨어져 500 이 된다(테스트로 확인)
     @ExceptionHandler(BusinessException.class)
     ResponseEntity<Object> handleBusiness(BusinessException e) {
-        log.info("business error code={} reason={}", e.errorCode(), e.reason());
-        return json(e.errorCode().status(), ApiResponse.failure(e.errorCode()));
+        log.info("business error code={}", e.errorCode());
+        return failure(e.errorCode());
     }
 
     // 락 대기 상한(lock_timeout, 55P03)을 넘기면 CannotAcquireLockException 이 온다(AccountConcurrencyTest 가 확인)
@@ -54,8 +56,7 @@ class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
     ResponseEntity<Object> handleLockConflict(PessimisticLockingFailureException e) {
         String sqlState = e.getMostSpecificCause() instanceof SQLException sql ? sql.getSQLState() : null;
         log.warn("lock conflict: {} sqlState={}", e.getClass().getSimpleName(), sqlState);
-        ErrorCode code = ErrorCode.CONCURRENT_TRANSACTION;
-        return json(code.status(), ApiResponse.failure(code));
+        return failure(ErrorCode.CONCURRENT_TRANSACTION);
     }
 
     // Spring 이 타입으로 알려 주는 DB 시간 초과만 503 으로 답한다(DbTimeoutTest 가 확인)
@@ -66,8 +67,7 @@ class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
     @ExceptionHandler({QueryTimeoutException.class, TransactionTimedOutException.class})
     ResponseEntity<Object> handleDbTimeout(Exception e) {
         log.warn("db timeout: {}", e.getClass().getSimpleName());
-        ErrorCode code = ErrorCode.SERVICE_BUSY;
-        return json(code.status(), ApiResponse.failure(code));
+        return failure(ErrorCode.SERVICE_BUSY);
     }
 
     // 처리기가 없으면 예외가 서블릿 밖으로 나가 Spring Boot 기본 오류 응답이 된다
@@ -76,7 +76,7 @@ class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
         return unexpected(e, ErrorCode.INTERNAL_ERROR.status(), new HttpHeaders());
     }
 
-    // 요청 검증 위반은 위반한 제약에 단 코드로 답한다(ValidationCode). 본문(@Valid)이면 첫 번째, 매개변수 제약(@Pattern 등)이
+    // 요청 검증 위반은 위반한 제약의 message 에 단 코드로 답한다(codeOf). 본문(@Valid)이면 첫 번째, 매개변수 제약(@Pattern 등)이
     // 있는 메서드면 두 번째 예외로 온다(Spring 이 메서드 검증으로 바꾼다)
     @Override
     protected ResponseEntity<Object> handleMethodArgumentNotValid(
@@ -106,7 +106,7 @@ class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
                     violations.add(describe(objectError));
                 } else {
                     ConstraintViolation<?> violation = result.unwrap(error, ConstraintViolation.class);
-                    codes.add(ValidationCode.of(violation));
+                    codes.add(codeOf(violation));
                     violations.add(result.getMethodParameter().getParameterName() + ":" + constraintName(violation));
                 }
             }
@@ -114,10 +114,12 @@ class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
         return validationFailure(status, headers, codes, violations);
     }
 
-    // 거부 사유를 로그에 남긴다(레슨 10 사용자 결정): 어느 필드가 어떤 제약을 어겼는지만. 거부된 값은 남기지 않는다(개인정보)
+    // 어느 필드가 어떤 제약을 어겼는지만 로그에 남긴다. 거부된 값은 남기지 않는다(개인정보)
+    // 위반이 여럿이고 코드가 서로 다르면 INVALID_REQUEST 다(예: 계좌번호 형식과 금액이 함께 틀림)
     private static ResponseEntity<Object> validationFailure(
             HttpStatusCode status, HttpHeaders headers, List<ErrorCode> codes, List<String> violations) {
-        ErrorCode code = ValidationCode.combine(codes);
+        Set<ErrorCode> distinct = Set.copyOf(codes);
+        ErrorCode code = distinct.size() == 1 ? distinct.iterator().next() : ErrorCode.INVALID_REQUEST;
         log.info("validation rejected code={} violations={}", code, violations);
         return json(status, headers, ApiResponse.failure(code));
     }
@@ -142,10 +144,20 @@ class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
     // 바인딩 오류에는 제약 위반이 아닌 것(타입 변환 실패 등)도 있다. 그건 형식 오류다. 제약 위반이 아닌데 꺼내면 예외가 나 500 이 된다
     private static ErrorCode codeOf(ObjectError error) {
         return error.contains(ConstraintViolation.class)
-                ? ValidationCode.of(error.unwrap(ConstraintViolation.class))
+                ? codeOf(error.unwrap(ConstraintViolation.class))
                 : ErrorCode.INVALID_REQUEST;
     }
 
+    // 업무 코드가 있는 제약은 message 에 코드 이름을 단다(예: @Positive(message = "INVALID_AMOUNT")). 같은 잘못된 값이면
+    // 요청 검증이 거부하든 엔티티가 거부하든 같은 코드다. 코드 이름이 아닌 message(@NotNull 기본값 등)는 형식 오류다
+    private static ErrorCode codeOf(ConstraintViolation<?> violation) {
+        String name = violation.getMessageTemplate();
+        return Arrays.stream(ErrorCode.values())
+                .filter(code -> code.name().equals(name))
+                .findFirst()
+                .orElse(ErrorCode.INVALID_REQUEST);
+    }
+
     // 요청 검증(400)·없는 경로(404)·지원하지 않는 메서드(405) 같은 Spring 기본 예외는 부모 클래스를 거쳐 여기로 온다
     // 상태 코드와 헤더(405 의 Allow 등)는 Spring 이 정한 값을 그대로 쓰고 본문만 바꾼다
     // Spring 이 만든 본문(ProblemDetail)은 버린다. detail·instance 에 요청 경로(계좌번호)가 실린다(테스트로 확인)
@@ -198,7 +210,8 @@ class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
                 .body(body);
     }
 
-    private static ResponseEntity<Object> json(HttpStatusCode statusCode, Object body) {
-        return json(statusCode, new HttpHeaders(), body);
+    // 업무 오류·충돌·시간 초과는 ErrorCode 가 정한 상태로 답한다. 요청 검증과 Spring 기본 예외는 Spring 이 정한 상태를 그대로 쓴다
+    private static ResponseEntity<Object> failure(ErrorCode code) {
+        return json(code.status(), new HttpHeaders(), ApiResponse.failure(code));
     }
 }
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/RejectReason.java b/hyunsu/src/main/java/com/pocketbank/shared/RejectReason.java
deleted file mode 100644
index 59f5389..0000000
--- a/hyunsu/src/main/java/com/pocketbank/shared/RejectReason.java
+++ /dev/null
@@ -1,29 +0,0 @@
-package com.pocketbank.shared;
-
-// 업무 오류의 내부 거부 사유. 로그에만 남고 응답에는 나가지 않는다(응답은 ErrorCode 뿐)
-// 자유 문자열이 아니라 enum 인 이유: 사유에 입력값(금액·이름·계좌번호)을 이어 붙이는 실수를 컴파일러가 막는다
-// 사유가 자기 ErrorCode 를 갖는다. 코드와 사유를 따로 받으면 어긋난 짝(INVALID_AMOUNT + OWNER_NAME_TOO_LONG)도 컴파일된다
-public enum RejectReason {
-    // 사유를 붙이지 않은 거부. 정한 코드가 없어 BusinessException(ErrorCode) 만 쓴다
-    UNSPECIFIED(null),
-
-    OWNER_NAME_MISSING(ErrorCode.INVALID_OWNER_NAME),
-    OWNER_NAME_BLANK(ErrorCode.INVALID_OWNER_NAME),
-    OWNER_NAME_FORBIDDEN_CHARACTER(ErrorCode.INVALID_OWNER_NAME),
-    OWNER_NAME_TOO_LONG(ErrorCode.INVALID_OWNER_NAME),
-
-    AMOUNT_NOT_POSITIVE(ErrorCode.INVALID_AMOUNT),
-    AMOUNT_OVER_MAXIMUM(ErrorCode.INVALID_AMOUNT),
-    AMOUNT_HAS_FRACTION(ErrorCode.INVALID_AMOUNT);
-
-    private final ErrorCode errorCode;
-
-    RejectReason(ErrorCode errorCode) {
-        this.errorCode = errorCode;
-    }
-
-    // UNSPECIFIED 면 null 이라 밖에 열지 않는다. BusinessException 만 쓴다
-    ErrorCode errorCode() {
-        return errorCode;
-    }
-}
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/ValidationCode.java b/hyunsu/src/main/java/com/pocketbank/shared/ValidationCode.java
deleted file mode 100644
index 7533c7b..0000000
--- a/hyunsu/src/main/java/com/pocketbank/shared/ValidationCode.java
+++ /dev/null
@@ -1,42 +0,0 @@
-package com.pocketbank.shared;
-
-import jakarta.validation.ConstraintViolation;
-import jakarta.validation.Payload;
-import java.util.Collection;
-import java.util.Set;
-
-// 요청 검증(Bean Validation) 위반을 오류 코드로 옮긴다(레슨 10 사용자 결정: 제약의 payload 에 코드를 단다)
-// 같은 잘못된 값이면 요청 검증이 거부하든 엔티티가 거부하든 같은 코드다. 예: 금액 0 은 @Positive, 소수는 엔티티가 거부하지만 둘 다 INVALID_AMOUNT
-// payload 가 없는 제약(필수값 @NotNull 등)은 형식 오류 INVALID_REQUEST 다
-public final class ValidationCode {
-
-    private ValidationCode() {}
-
-    public interface InvalidAmount extends Payload {}
-
-    public interface InvalidOwnerName extends Payload {}
-
-    public interface InvalidAccountNumber extends Payload {}
-
-    static ErrorCode of(ConstraintViolation<?> violation) {
-        Set<Class<? extends Payload>> payload =
-                violation.getConstraintDescriptor().getPayload();
-        if (payload.contains(InvalidAmount.class)) {
-            return ErrorCode.INVALID_AMOUNT;
-        }
-        if (payload.contains(InvalidOwnerName.class)) {
-            return ErrorCode.INVALID_OWNER_NAME;
-        }
-        if (payload.contains(InvalidAccountNumber.class)) {
-            return ErrorCode.INVALID_ACCOUNT_NUMBER;
-        }
-        return ErrorCode.INVALID_REQUEST;
-    }
-
-    // 위반이 여럿이고 코드가 서로 다르면 INVALID_REQUEST 다. 형식 오류(빠진 값)를 먼저 고쳐야 나머지를 판단할 수 있다
-    // 예: 예금주 이름이 없으면 @NotNull(INVALID_REQUEST)과 @NotBlank(INVALID_OWNER_NAME)가 함께 위반된다
-    static ErrorCode combine(Collection<ErrorCode> codes) {
-        Set<ErrorCode> distinct = Set.copyOf(codes);
-        return distinct.size() == 1 ? distinct.iterator().next() : ErrorCode.INVALID_REQUEST;
-    }
-}
```

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `AccountControllerTest` | 새 테스트: 이모지 50자 이름은 201로 개설된다(재현). 로그 테스트에서 `reason=` 단언을 지웠다. 지운 제약을 가리키던 주석 세 곳을 고쳤다 |
| `ValidAccountNumberTest` | payload 대신 "위반 하나로 보고되고 message가 `INVALID_ACCOUNT_NUMBER`"를 본다 |
| `BusinessExceptionTest` | 사유 관련 테스트를 지우고 "5xx로는 만들 수 없다"만 남겼다 |

## 검증

- **재현:** 새 테스트 "예금주 이름의 길이는 글자 수로 센다"가 수정 전에 `400 BAD_REQUEST`로 실패했고, 수정 후 통과한다.
- **`./gradlew check`:** 종료 코드 0. `test` 469개 통과(사유 테스트를 지워 줄었다)
- **서브 에이전트 검증:**

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음 | — |
| SHOULD IMPROVE | 테스트 주석 두 곳이 지운 `@NotBlank`·`@Size`를 가리킨다 | 고쳤다 |
| SHOULD IMPROVE | ROADMAP ⓓ에 이미 한 `@Size` 제거가 남아 있다 | ⓒ로 옮기고 ✅를 달았다 |
| SHOULD IMPROVE | `failure()` 주석이 코드를 반복한다 | 이유(Spring이 정한 상태와 다르다)로 바꿨다 |
| SHOULD IMPROVE | 잘못된 이름이 시퀀스 번호를 쓴 뒤 엔티티에서 거부된다. 입구의 길이 상한도 사라졌다 | DEFER. 번호 빈칸은 정상이고(숨은 문자 이름은 원래 그랬다), 큰 본문은 요청 본문 크기 상한으로 따로 다룬다 |
| ALTERNATIVE | message 오타(`INVALID_AMOUT`)는 컴파일러가 못 잡고 `INVALID_REQUEST`로 떨어진다 | 쓰는 곳을 모두 HTTP 테스트가 덮는다 |
| ALTERNATIVE | 400이 아닌 코드 이름을 message에 달면 HTTP 400에 다른 상태용 code가 나간다 | 일어나지 않은 경우를 막는 방어라 넣지 않는다 |
| DEFER | 거부 세부 사유 로그, 요청 본문 크기 상한 | 필요해질 때 |
| KEEP | `getMessageTemplate()`은 보간 전 값이다(`ValidationMessages` 파일 없음). 응답에 위반 message가 새지 않는다. `BusinessException`의 4xx 검사, 금액 `@Positive` | — |

## 남은 작업

- ⓓ 과한 방어 줄이기: Sentry 설정 실수 대비, 커서 키 지우기, 커서 정규형 검사, 이름 숨은 문자 범주
- ⓔ 테스트 반복 정리 한 묶음

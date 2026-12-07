# 레슨 11c · ②-d-2 중복 방어 정리: 채널·공통 계층

- 범위: 컨트롤러·예외 처리기·커서 코덱에서 앞단이 이미 막거나 들어올 경로가 없는 검사를 지운다(A1, A5, A6, R11 + 리뷰에서 나온 바인딩 오류 분기)
- 상태: 푸시
- 사용자 결정
  - A1: 금액 규칙은 엔티티(`AccountEntity.requireWholeWon`) 한 곳에 둔다. DTO의 `@Positive`를 지운다
  - A5·A6: 반환값 검증 5xx 분기와 traceId 대체값을 지운다
  - 유지: A2 `IdempotencyKey`의 null·빈 문자열 검사, A4 `getLines()`의 `List.copyOf`, A7 `BusinessException`의 4xx 검사

---

## 지운 것과 이미 막는 곳

| 지운 검사 | 이미 막는 곳 / 들어올 경로가 없는 이유 |
|---|---|
| 입금·출금·이체 DTO의 `@Positive(message = "INVALID_AMOUNT")` | `AccountEntity.requireWholeWon()`이 null·0 이하·소수·최댓값 초과를 같은 `INVALID_AMOUNT`로 거부한다. 금액 계산은 이 검사를 통과한 값으로만 한다 |
| 메서드 검증 예외의 5xx 분기 | 반환값 검증을 쓰는 곳이 없다(`@Validated`·반환 타입 제약 없음) |
| `unexpected()`의 traceId 대체값 | `TraceIdFilter`(가장 먼저 도는 필터)가 모든 요청에서 MDC를 채운다. 처리기는 그 안에서 돈다 |
| `CursorCodec.decode()`의 null 검사 | 호출하는 곳은 컨트롤러 하나이고 `cursor == null`이면 부르지 않는다 |
| `codeOf(ObjectError)`·`describe()`의 "제약 위반이 아닌 바인딩 오류" 분기 | `@ModelAttribute`가 없다. 본문 타입 오류는 `HttpMessageNotReadableException`으로 따로 온다 |

### 바뀌는 동작 (A1)

- 0 이하 금액도 이제 소수 금액처럼 서비스까지 들어간다. 멱등 행 INSERT와 계좌 락을 잡은 뒤 엔티티에서 거부되고, 같은 트랜잭션이라 모두 롤백된다
- 오류 우선순위가 바뀐다. 0 이하 금액이라도 `IDEMPOTENCY_KEY_REUSED`, `ACCOUNT_NOT_FOUND`, `ACCOUNT_CLOSED`·`ACCOUNT_SUSPENDED`, `SAME_ACCOUNT_TRANSFER`가 `INVALID_AMOUNT`보다 먼저 나간다(소수 금액은 원래 이 순서였다)

## 운영 코드 diff

### `AccountController.java`

```diff
@@ -12,7 +12,6 @@ import jakarta.validation.constraints.Max;
 import jakarta.validation.constraints.Min;
 import jakarta.validation.constraints.NotNull;
 import jakarta.validation.constraints.Pattern;
-import jakarta.validation.constraints.Positive;
 import java.math.BigDecimal;
 import java.time.Instant;
 import java.util.List;
@@ -119,17 +118,14 @@ class AccountController {
     // 빠진 값만 여기서 거부한다. 나머지 이름 규칙은 AccountEntity 한 곳에 있다
     record OpenAccountRequest(@NotNull String ownerName) {}
 
-    // 소수·최댓값은 AccountEntity 가 거부한다. 여기서는 0 이하만 막고 message 에 엔티티와 같은 코드 이름을 단다
-    record DepositRequest(
-            @NotNull @Positive(message = "INVALID_AMOUNT") BigDecimal amount) {}
+    // 빠진 값만 여기서 거부한다. 금액 규칙(양수·원 단위·최댓값)은 AccountEntity 한 곳에 있다
+    record DepositRequest(@NotNull BigDecimal amount) {}
 
-    record WithdrawalRequest(
-            @NotNull @Positive(message = "INVALID_AMOUNT") BigDecimal amount) {}
+    record WithdrawalRequest(@NotNull BigDecimal amount) {}
 
     record TransferRequest(
             @NotNull @ValidAccountNumber String toAccountNumber,
-
-            @NotNull @Positive(message = "INVALID_AMOUNT") BigDecimal amount) {}
+            @NotNull BigDecimal amount) {}
 
     // API 전용 enum 을 둔다. 계정계 enum 을 그대로 실으면 상수 이름을 바꿀 때 JSON 값이 함께 바뀐다
     record AccountResponse(
```

### `GlobalExceptionHandler.java`

```diff
@@ -6,9 +6,7 @@ import java.util.ArrayList;
 import java.util.Arrays;
 import java.util.List;
 import java.util.Map;
-import java.util.Objects;
 import java.util.Set;
-import java.util.UUID;
 import org.slf4j.Logger;
 import org.slf4j.LoggerFactory;
 import org.slf4j.MDC;
@@ -86,10 +84,6 @@ class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
     @Override
     protected ResponseEntity<Object> handleHandlerMethodValidationException(
             HandlerMethodValidationException ex, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
-        // 반환값 검증 실패(5xx)는 서버 버그다. 요청 오류 코드로 덮지 않는다
-        if (status.is5xxServerError()) {
-            return unexpected(ex, status, headers);
-        }
         List<ErrorCode> codes = new ArrayList<>();
         List<String> violations = new ArrayList<>();
         for (ParameterValidationResult result : ex.getParameterValidationResults()) {
@@ -116,13 +110,10 @@ class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
         return json(status, headers, ApiResponse.failure(code));
     }
 
-    // 예: amount:Positive
+    // 예: toAccountNumber:ValidAccountNumber
     private static String describe(ObjectError error) {
         String target = error instanceof FieldError fieldError ? fieldError.getField() : error.getObjectName();
-        String constraint = error.contains(ConstraintViolation.class)
-                ? constraintName(error.unwrap(ConstraintViolation.class))
-                : error.getCode();
-        return target + ":" + constraint;
+        return target + ":" + constraintName(error.unwrap(ConstraintViolation.class));
     }
 
     private static String constraintName(ConstraintViolation<?> violation) {
@@ -133,14 +124,12 @@ class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
                 .getSimpleName();
     }
 
-    // 함정: 타입 변환 실패 같은 바인딩 오류는 제약 위반이 아니다. 확인 없이 unwrap 하면 예외가 나 500 이 된다
+    // 본문 타입 오류는 HttpMessageNotReadableException 으로 따로 온다. @ModelAttribute 를 쓰면 바인딩 오류가 섞여 unwrap 이 실패한다
     private static ErrorCode codeOf(ObjectError error) {
-        return error.contains(ConstraintViolation.class)
-                ? codeOf(error.unwrap(ConstraintViolation.class))
-                : ErrorCode.INVALID_REQUEST;
+        return codeOf(error.unwrap(ConstraintViolation.class));
     }
 
-    // 제약 message 에 단 ErrorCode 이름(예: @Positive(message = "INVALID_AMOUNT"))을 코드로 쓴다. 아니면 형식 오류다
+    // 제약 message 에 단 ErrorCode 이름(예: @ValidAccountNumber 의 INVALID_ACCOUNT_NUMBER)을 코드로 쓴다. 아니면 형식 오류다
     private static ErrorCode codeOf(ConstraintViolation<?> violation) {
         String name = violation.getMessageTemplate();
         return Arrays.stream(ErrorCode.values())
@@ -179,8 +168,7 @@ class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
 
     // 응답에는 고정 문구만 싣는다. 예외 메시지에 SQL·내부 값이 들어 있을 수 있다
     private ResponseEntity<Object> unexpected(Exception e, HttpStatusCode statusCode, HttpHeaders headers) {
-        String traceId = Objects.requireNonNullElseGet(
-                MDC.get(TraceIdFilter.MDC_KEY), () -> UUID.randomUUID().toString());
+        String traceId = MDC.get(TraceIdFilter.MDC_KEY);
         log.error("unexpected error traceId={}", traceId, e);
         errorReporter.reportHttpUnexpected(e, traceId);
         return json(statusCode, headers, ApiResponse.failure(ErrorCode.INTERNAL_ERROR, Map.of("traceId", traceId)));
```

- `codeOf(ObjectError)` 주석: 바인딩 오류 분기를 지운 대신, `@ModelAttribute`를 들이면 `unwrap`이 실패한다는 함정을 적었다
- `codeOf(ConstraintViolation)` 매핑은 남는다. `@ValidAccountNumber`가 `INVALID_ACCOUNT_NUMBER`를 쓴다

### `CursorCodec.java`

```diff
@@ -57,9 +57,6 @@ class CursorCodec {
 
     // 위조·변조·형식 오류·다른 계좌·모르는 버전은 모두 같은 업무 오류다. 어느 것인지 알려 주면 위조에 힌트가 된다
     long decode(String accountNumber, String cursor) {
-        if (cursor == null) {
-            throw new BusinessException(ErrorCode.INVALID_CURSOR);
-        }
         byte[] raw;
         try {
             raw = Base64.getUrlDecoder().decode(cursor);
```

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `AccountControllerTest` | 금액 거부 케이스(0·-1000)는 그대로 두고 주석만 "null만 요청 검증, 나머지는 엔티티"로 고침. "위반 코드가 여럿이면 `INVALID_REQUEST`" 케이스는 금액 0 대신 금액이 빠진 본문(`@NotNull` + `@ValidAccountNumber`)으로. 검증 거부 로그 테스트는 `amount:Positive` 대신 이체의 `toAccountNumber:ValidAccountNumber`로 |
| `CursorCodecTest` | `커서가_null이면_거부한다` 지움 |
| `GlobalExceptionHandlerTest` | MDC가 빈 채로 처리기를 직접 부르던 테스트와 쓰지 않는 import 지움 |

## 확인

| 확인 | 결과 |
|---|---|
| 변이: `requireWholeWon()`의 `amount.signum() <= 0` 검사를 뺌 | `AccountControllerTest`의 입금·출금·이체 0원·-1000원 6개가 500으로 실패(원래대로 되돌림). 이제 엔티티가 유일한 양수 검사이고 테스트가 지킨다 |
| 바인딩 오류 분기 제거 후 전체 check | 실패 없음. 이 분기를 지나는 경로가 테스트에도 없었다 |

## 검증

- `./gradlew check` 종료 코드 0, 테스트 478개 통과(지운 테스트 2개만큼 줄어듦)
  - 첫 check는 테스트는 통과했지만 Spotless 형식 위반(이체 DTO 한 줄이 길었다)으로 1이 나왔다. `spotlessApply` 후 통과
- 서브 에이전트 리뷰(읽기 전용)
  - MUST FIX: 없음. 0 이하 금액이 엔티티 검사 전에 지나는 곳(요청 해시, 멱등 INSERT)은 같은 트랜잭션이라 롤백되고, 한도 계산·잔액 계산은 검증된 값만 쓴다
  - SHOULD IMPROVE(반영): `codeOf(ObjectError)`·`describe()`의 바인딩 오류 분기도 들어올 경로가 없다
  - ALTERNATIVE: 서비스 입구에서 금액을 `Won` 값 타입으로 감싸면 멱등 INSERT·락 전에 거부하면서 규칙도 한 곳에 둔다. 구조 변경이 커서 하지 않음
  - DEFER: 0 이하 요청도 락을 잡는 비용. 인증·요청 제한 레슨에서 다시 본다
  - KEEP: `codeOf(ConstraintViolation)` 매핑, `handleExceptionInternal`의 `response == null` 검사(응답이 이미 나간 실제 경로), `TransferRequest.toAccountNumber`의 `@NotNull`(`@ValidAccountNumber`는 null을 통과시킨다)

## 바뀐 파일

- `src/main/java/com/pocketbank/channel/api/AccountController.java`
- `src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java`
- `src/main/java/com/pocketbank/channel/api/CursorCodec.java`
- `src/test/java/com/pocketbank/channel/api/AccountControllerTest.java`
- `src/test/java/com/pocketbank/channel/api/CursorCodecTest.java`
- `src/test/java/com/pocketbank/shared/GlobalExceptionHandlerTest.java`
- `docs/changes/11c-closing-2d-2.md`, `ROADMAP.md`

## 남은 작업

- ②-d-3 계정계 도메인: 개설 null 검사(R8), 예금주 null(R9), 쪽 크기 범위(R10), 계좌번호 범위(R14), 거래 내역 `case null`(R15)
- ②-d-4 결과 타입·멱등 저장: `TransactionResult` null 검사(R12), 결과 없는 멱등 기록(R13), `TransactionPage` 방어 복사(R16), 업무 규칙과 겹치는 복잡한 CHECK 개별 검토
- ③ 마감 로직

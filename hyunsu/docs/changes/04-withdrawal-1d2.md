# 레슨 4 · ①-d2 금액 거부는 400 INVALID_AMOUNT, 잔액 한도 초과는 422 BALANCE_LIMIT_EXCEEDED

- 범위: 엔티티의 금액 검사(없음·0 이하·소수·최댓값 초과)는 `BusinessException(INVALID_AMOUNT)`, 입금 후 잔액이 `NUMERIC(19,0)` 최댓값을 넘으면 `BusinessException(BALANCE_LIMIT_EXCEEDED)`를 던진다
- 상태: 커밋 전
- 코드 파일 5개(①-d1과 같은 구성, 사용자 승인 범위): 운영 `ErrorCode`·`AccountEntity`, 테스트 3개. `AccountController`는 주석만 고쳤다
- 422는 `HttpStatus.UNPROCESSABLE_CONTENT`를 쓴다. 확인: spring-web 7.0.10 소스에서 `UNPROCESSABLE_ENTITY`는 `@Deprecated(since = "7.0")`

```json
// 전: HTTP 400 (컨트롤러 임시 처리기). 소수 금액도, 잔액 한도 초과도 같은 응답
{ "detail": "Invalid account request.", "instance": "/api/accounts/100-.../deposits", ... }
// 후: 소수 금액 → HTTP 400
{ "code": "INVALID_AMOUNT", "message": "금액을 확인해 주세요", "data": null }
// 후: 잔액 한도 초과 → HTTP 422
{ "code": "BALANCE_LIMIT_EXCEEDED", "message": "잔액 한도를 넘어 입금할 수 없습니다", "data": null }
```

---

## 운영 코드

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java
@@ -125,7 +125,7 @@ class AccountEntity {
         BigDecimal won = requireWholeWon(amount);
         BigDecimal newBalance = balance.add(won);
         if (newBalance.compareTo(MAX_BALANCE) > 0) {
-            throw new IllegalArgumentException("balance must be at most " + MAX_BALANCE);
+            throw new BusinessException(ErrorCode.BALANCE_LIMIT_EXCEEDED);
         }
         this.balance = newBalance;
         return won;
@@ -135,16 +135,16 @@ class AccountEntity {
     // 100.0, 1E+3 처럼 소수부가 0인 표현은 정수로 보고 scale 0 으로 맞춘다
     private static BigDecimal requireWholeWon(BigDecimal amount) {
         if (amount == null || amount.signum() <= 0) {
-            throw new IllegalArgumentException("amount must be positive");
+            throw new BusinessException(ErrorCode.INVALID_AMOUNT);
         }
         // setScale 보다 먼저 본다. 지수가 큰 값은 setScale 이 10 의 거듭제곱을 실제로 계산한다
         // (확인: 1E+2147483647 은 ArithmeticException, 1E+100000000 은 약 33초). compareTo 는 바로 끝난다
         if (amount.compareTo(MAX_BALANCE) > 0) {
-            throw new IllegalArgumentException("amount must be at most " + MAX_BALANCE);
+            throw new BusinessException(ErrorCode.INVALID_AMOUNT);
         }
         BigDecimal stripped = amount.stripTrailingZeros();
         if (stripped.scale() > 0) {
-            throw new IllegalArgumentException("amount must be a whole number of won");
+            throw new BusinessException(ErrorCode.INVALID_AMOUNT);
         }
         return stripped.setScale(0);
     }
diff --git a/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java b/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
--- a/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
+++ b/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
@@ -48,10 +48,8 @@ class AccountController {
         return ApiResponse.success(AccountResponse.from(accountApi.deposit(accountNumber, request.amount())));
     }
 
-    // 계정계 엔티티가 거부한 금액(소수·최댓값 초과)을 500 대신 400 으로 돌려준다
-    // 임시 처리(레슨 4 ①-d2 에서 금액을 업무 오류로 바꾸고 ①-d3 에서 지운다). 한계: 코드 버그로 나는 IllegalArgumentException
-    // (예: 시퀀스 상한과 MAX_SEQUENCE 불일치)도 400 으로 보인다. 그래서 응답과 별개로 로그를 남긴다
-    // 예외 메시지에는 입력값이 들어가지 않는다. 응답에는 고정 문구만 쓴다
+    // 임시 처리(레슨 4 ①-d3 에서 지운다). 고객 입력 거부는 이제 BusinessException 이라 여기로 오지 않는다
+    // 남은 건 서버 쪽 코드 버그(계좌번호 생성, 원장 불변식 등)뿐인데 400 으로 보인다. 그래서 로그를 남긴다
     @ExceptionHandler(IllegalArgumentException.class)
     ProblemDetail handleInvalidInput(IllegalArgumentException e) {
         log.warn("account request rejected: {}", e.getMessage());
@@ -60,7 +58,7 @@ class AccountController {
 
     record OpenAccountRequest(@NotBlank @Size(max = 50) String ownerName) {}
 
-    // 소수·최댓값은 계정계 엔티티 규칙이 거부한다(위 처리기가 400 으로). 여기서 같은 규칙을 다시 쓰지 않는다
+    // 소수·최댓값은 계정계 엔티티 규칙이 거부한다(INVALID_AMOUNT). 여기서 같은 규칙을 다시 쓰지 않는다
     record DepositRequest(@NotNull @Positive BigDecimal amount) {}
 
     // 계정계 결과를 그대로 내보내지 않고 API 전용 형식으로 옮긴다. 계정계 결과가 바뀌어도 API 응답은 따로 관리한다
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java b/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
--- a/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
@@ -8,7 +8,10 @@ public enum ErrorCode {
     NOT_FOUND(HttpStatus.NOT_FOUND, "요청한 API 가 없습니다"),
     METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "지원하지 않는 요청 방식입니다"),
     INVALID_OWNER_NAME(HttpStatus.BAD_REQUEST, "예금주 이름을 확인해 주세요"),
+    INVALID_AMOUNT(HttpStatus.BAD_REQUEST, "금액을 확인해 주세요"),
     ACCOUNT_NOT_FOUND(HttpStatus.NOT_FOUND, "계좌를 찾을 수 없습니다"),
+    // 금액 자체는 맞지만 지금 계좌 상태로는 처리할 수 없다. 형식 오류(400)와 나눠 422 로 둔다
+    BALANCE_LIMIT_EXCEEDED(HttpStatus.UNPROCESSABLE_CONTENT, "잔액 한도를 넘어 입금할 수 없습니다"),
     INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "일시적인 오류가 발생했습니다");
 
     private final HttpStatus status;
```

- `ErrorCode`: `INVALID_AMOUNT`(400), `BALANCE_LIMIT_EXCEEDED`(422)를 추가했다. 금액 형식이 틀린 것(고쳐서 다시 보내면 됨)과, 금액은 맞지만 계좌 상태 때문에 못 받는 것을 나눈다
- `AccountEntity`: 검사 순서와 조건은 그대로 두고 던지는 예외만 바꿨다. 지수가 큰 값을 `setScale` 전에 거부하는 순서도 그대로다
- `AccountController`: 주석만 고쳤다. 임시 처리기에 남은 건 서버 쪽 코드 버그(계좌번호 생성, 원장 불변식 등)뿐이다

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `AccountEntityTest` | 금액 거부 단언을 `assertRejected(…, INVALID_AMOUNT)`로, 잔액 한도 초과를 `BALANCE_LIMIT_EXCEEDED`로. `assertRejectedName`도 같은 헬퍼를 쓰게 정리 |
| `AccountServiceTest` | 소수 금액 입금이 `BusinessException(INVALID_AMOUNT)`이고 원장을 쓰지 않는지 확인. 잔액 한도 초과 입금이 `BALANCE_LIMIT_EXCEEDED`이고 원장은 첫 입금분 1건만 저장되는지 확인하는 테스트 추가 |
| `AccountControllerTest` | 소수·최댓값 초과 금액이 400 `INVALID_AMOUNT`(전: `ProblemDetail`). 잔액 한도 초과 422 `BALANCE_LIMIT_EXCEEDED` 테스트 추가(최댓값 입금 후 1원). 헬퍼 `expectDeposit(상태, code)`·`balanceOf` 추가 |

## 검증

- 재현: `ErrorCode` 값만 추가하고 테스트를 먼저 바꾸자 9개 실패(엔티티 4, 서비스 1, API 4)
- 수정 후: `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 117개 통과(실패·에러 0). 서브 에이전트 반영 뒤 한 번 더 실행(첫 실행은 spotless 포맷만 실패 → `spotlessApply` 후 통과)

### 서브 에이전트 검증

| 구분 | 지적 | 처리 |
|---|---|---|
| must-fix | 없음. 고객 금액으로 나는 IAE 경로가 남지 않았고, `BusinessException`이라 롤백되며 엔티티가 검사를 통과한 뒤에만 잔액을 바꾼다 | — |
| should | 422 경로에서 원장이 쓰이지 않았는지 보는 테스트가 없다 | `AccountServiceTest`에 추가 |
| should | 금액 null·0·음수는 `@Valid`에서 `INVALID_REQUEST`, 소수·최댓값은 `INVALID_AMOUNT`라 금액 오류 `code`가 두 갈래다 | 사용자 결정: 지금 동작 유지. 레슨 10에서 매핑 통일(필수값·JSON 형식 → `INVALID_REQUEST`, 0·음수·소수·최댓값 → `INVALID_AMOUNT`, 거래 후 한도 → `BALANCE_LIMIT_EXCEEDED`). 컨트롤러·엔티티 검증은 지우지 않는다. ROADMAP 레슨 10에 적음 |
| should | 거부 사유가 로그에 없다. 지금은 입력값으로 재현되니 급하지 않고, 넣는다면 응답에 안 나가는 내부 `reason`(고정 문자열, 입력값 제외)을 INFO 로그에만 | 사용자 결정: 레슨 10(관측성)으로 미룸. ROADMAP에 적음 |
| nit | 임시 처리기 주석이 "계좌번호·개설 시각 버그뿐"이라 좁다(원장 불변식 IAE 등도 온다) | "서버 쪽 코드 버그(계좌번호 생성, 원장 불변식 등)"로 |
| nit | `expectDeposit`이 실패 응답의 `data`·`message`를 보지 않는다 | 그대로. 404·이름 테스트에서 이미 확인 |
| 확인 | ROADMAP ⬜, 묶음 보고서 없음 | 리뷰 시점 이후 작성 |

## 바뀐 파일

- `src/main/java/com/pocketbank/shared/ErrorCode.java`
- `src/main/java/com/pocketbank/account/domain/AccountEntity.java`
- `src/main/java/com/pocketbank/channel/api/AccountController.java` (주석만)
- `src/test/java/com/pocketbank/account/domain/AccountEntityTest.java`
- `src/test/java/com/pocketbank/account/domain/AccountServiceTest.java`
- `src/test/java/com/pocketbank/channel/api/AccountControllerTest.java`
- `ROADMAP.md`, `docs/changes/04-withdrawal.md`, 이 문서

## 남은 작업

- 레슨 10: 금액 오류 `code` 매핑 통일, 거부 사유 로그(둘 다 사용자 결정으로 미룸)
- ①-d3: `AccountController` 임시 처리기 삭제 → 서버 버그는 500 + `traceId`. `GlobalExceptionHandlerTest`의 업무 오류 예시를 `ACCOUNT_NOT_FOUND`로
- ② 출금 규칙과 전표, ③ 출금 API(422 `INSUFFICIENT_BALANCE`)

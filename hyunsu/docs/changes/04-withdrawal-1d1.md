# 레슨 4 · ①-d1 예금주 이름 거부는 400 INVALID_OWNER_NAME

- 범위: 엔티티가 예금주 이름을 거부하면 `BusinessException(INVALID_OWNER_NAME)`을 던진다. 서버가 만든 계좌번호·개설 시각이 틀리면 그대로 `IllegalArgumentException`(①-d3 이후 500)이다
- 상태: 커밋 전
- 계획 변경: ①-d를 ①-d1(이름) → ①-d2(금액·잔액 한도) → ①-d3(임시 처리기 삭제)로 나눴다. 오류 코드는 항목별로 둔다(`INVALID_OWNER_NAME`, `INVALID_AMOUNT`, `BALANCE_LIMIT_EXCEEDED`). 둘 다 사용자 결정
- 코드 파일 5개: 사용자 승인. 동작 하나를 바꾸면 엔티티·엔티티 테스트·서비스 테스트·API 테스트가 함께 바뀐다. 테스트 변경은 대부분 기대 예외만 바꾼 것이다

```json
// 전: HTTP 400 (컨트롤러 임시 처리기)
{ "detail": "Invalid account request.", "instance": "/api/accounts", ... }
// 후: HTTP 400
{ "code": "INVALID_OWNER_NAME", "message": "예금주 이름을 확인해 주세요", "data": null }
```

---

## 운영 코드

```diff
diff --git a/src/main/java/com/pocketbank/account/domain/AccountEntity.java b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java
@@ -1,6 +1,8 @@
 package com.pocketbank.account.domain;
 
 import com.pocketbank.account.AccountStatus;
+import com.pocketbank.shared.BusinessException;
+import com.pocketbank.shared.ErrorCode;
 import jakarta.persistence.Column;
 import jakarta.persistence.Entity;
 import jakarta.persistence.EnumType;
@@ -12,6 +14,7 @@ import jakarta.persistence.Table;
 import java.math.BigDecimal;
 import java.time.Instant;
 import java.time.temporal.ChronoUnit;
+import java.util.function.Function;
 
 // setter 는 두지 않는다. 계좌는 open() 으로만 만들고, 잔액은 이름 있는 도메인 메서드(deposit 등)로만 바꾼다
 @Entity
@@ -51,8 +54,13 @@ class AccountEntity {
             throw new IllegalArgumentException("openedAt must not be null");
         }
         AccountEntity account = new AccountEntity();
-        account.accountNumber = requireText(accountNumber, "accountNumber", ACCOUNT_NUMBER_MAX_LENGTH);
-        account.ownerName = requireText(ownerName, "ownerName", OWNER_NAME_MAX_LENGTH);
+        // 계좌번호는 서버가 만든 값이라 틀리면 버그(500)이고, 이름은 고객 입력이라 업무 오류(400)다
+        account.accountNumber = requireText(
+                accountNumber,
+                ACCOUNT_NUMBER_MAX_LENGTH,
+                reason -> new IllegalArgumentException("accountNumber " + reason));
+        account.ownerName = requireText(
+                ownerName, OWNER_NAME_MAX_LENGTH, reason -> new BusinessException(ErrorCode.INVALID_OWNER_NAME));
         account.balance = BigDecimal.ZERO;
         account.status = AccountStatus.ACTIVE;
         // TIMESTAMPTZ 는 마이크로초까지만 저장한다(그 아래는 반올림). 미리 잘라 두지 않으면
@@ -62,24 +70,24 @@ class AccountEntity {
     }
 
     // 채널계 검증과 별개로 여기서도 지킨다. 공백만 있는 문자열은 DB 의 NOT NULL 로 못 막는다
-    private static String requireText(String value, String name, int maxLength) {
+    private static String requireText(String value, int maxLength, Function<String, RuntimeException> rejected) {
         if (value == null) {
-            throw new IllegalArgumentException(name + " must not be blank");
+            throw rejected.apply("must not be blank");
         }
         // 앞뒤 공백·줄바꿈·탭은 지운다(복사·붙여넣기로 흔히 붙는다). 그 뒤 가운데 남은 숨은 문자는 거부한다
         String trimmed = stripUnicodeSpaces(value);
         if (trimmed.isEmpty()) {
-            throw new IllegalArgumentException(name + " must not be blank");
+            throw rejected.apply("must not be blank");
         }
         // 제어 문자(NUL 등)는 PostgreSQL 이 저장을 거부해 500 이 되고, 서식 문자(폭 없는 공백, ZWJ 등)·
         // 줄·문단 구분자·짝 없는 서로게이트는 보이지 않거나 깨진 글자로 저장된다
         // 서식 문자를 모두 거부하므로 ZWNJ 가 들어간 페르시아어 이름, 가족 이모지 시퀀스도 거부된다(의도한 결정)
         if (trimmed.codePoints().anyMatch(AccountEntity::isForbiddenChar)) {
-            throw new IllegalArgumentException(name + " must not contain control or invisible characters");
+            throw rejected.apply("must not contain control or invisible characters");
         }
         // length() 는 이모지·확장 한자를 2로 센다. VARCHAR 와 같은 글자 수 기준으로 센다
         if (trimmed.codePointCount(0, trimmed.length()) > maxLength) {
-            throw new IllegalArgumentException(name + " must be at most " + maxLength + " characters");
+            throw rejected.apply("must be at most " + maxLength + " characters");
         }
         return trimmed;
     }
diff --git a/src/main/java/com/pocketbank/channel/api/AccountController.java b/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
--- a/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
+++ b/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
@@ -48,8 +48,8 @@ class AccountController {
         return ApiResponse.success(AccountResponse.from(accountApi.deposit(accountNumber, request.amount())));
     }
 
-    // 계정계 엔티티가 거부한 입력(숨은 문자 등)을 500 대신 400 으로 돌려준다
-    // 임시 처리(레슨 4 에서 업무 오류 전용 예외로 바꾼다). 한계: 코드 버그로 나는 IllegalArgumentException
+    // 계정계 엔티티가 거부한 금액(소수·최댓값 초과)을 500 대신 400 으로 돌려준다
+    // 임시 처리(레슨 4 ①-d2 에서 금액을 업무 오류로 바꾸고 ①-d3 에서 지운다). 한계: 코드 버그로 나는 IllegalArgumentException
     // (예: 시퀀스 상한과 MAX_SEQUENCE 불일치)도 400 으로 보인다. 그래서 응답과 별개로 로그를 남긴다
     // 예외 메시지에는 입력값이 들어가지 않는다. 응답에는 고정 문구만 쓴다
     @ExceptionHandler(IllegalArgumentException.class)
diff --git a/src/main/java/com/pocketbank/shared/ErrorCode.java b/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
--- a/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
@@ -7,6 +7,7 @@ public enum ErrorCode {
     INVALID_REQUEST(HttpStatus.BAD_REQUEST, "요청 형식이 올바르지 않습니다"),
     NOT_FOUND(HttpStatus.NOT_FOUND, "요청한 API 가 없습니다"),
     METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "지원하지 않는 요청 방식입니다"),
+    INVALID_OWNER_NAME(HttpStatus.BAD_REQUEST, "예금주 이름을 확인해 주세요"),
     ACCOUNT_NOT_FOUND(HttpStatus.NOT_FOUND, "계좌를 찾을 수 없습니다"),
     INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "일시적인 오류가 발생했습니다");
 
```

- `ErrorCode`: `INVALID_OWNER_NAME`(400)을 추가했다
- `AccountEntity`: 공백 제거·숨은 문자·글자 수 검사는 계좌번호와 이름이 그대로 공유한다. 실패했을 때 어떤 예외를 던질지만 호출하는 쪽이 넘긴다. 이름은 고객 입력이라 업무 오류(400)이고, 계좌번호는 서버가 `nextAccountSequence` → `AccountNumber.format`으로 만든 값이라 틀리면 버그다
- `AccountController`: 주석만 고쳤다. 임시 처리기가 받는 것은 이제 금액 거부와 서버 버그뿐이다

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `AccountEntityTest` | 이름 거부 단언 13개를 `assertRejectedName`(`BusinessException` + `INVALID_OWNER_NAME`)으로. 계좌번호·개설 시각·금액 단언은 `IllegalArgumentException` 그대로 |
| `AccountServiceTest` | 공백 이름 개설이 `BusinessException(INVALID_OWNER_NAME)`인지 확인 |
| `AccountControllerTest` | 숨은 문자 이름이 400 `INVALID_OWNER_NAME`과 고정 문구 `message`로 나가는지 확인(전: `ProblemDetail` `detail`). 금액 헬퍼 주석의 묶음 번호를 ①-d2로 |

## 검증

- 재현: `ErrorCode` 값만 추가하고 테스트를 먼저 바꾸자 7개 실패(엔티티 5, 서비스 1, API 1)
- 수정 후: `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 115개 통과(실패·에러 0)

### 서브 에이전트 검증

| 구분 | 지적 | 처리 |
|---|---|---|
| must-fix | 없음 | — |
| should | ROADMAP·레슨 문서가 ①-d 한 줄로 남아 있고 묶음 보고서가 없다 | d1/d2/d3로 고치고 이 문서 작성 |
| should | `AccountController` 임시 처리기 주석이 "숨은 문자 등"을 받는다고 적혀 있다 | 금액 거부로 고치고 ①-d2·①-d3 계획을 적음 |
| should | 거부 사유(빈 값·숨은 문자·길이 초과)가 로그에서 사라졌다. 전에는 임시 처리기가 WARN으로 사유를 남겼다 | ①-d2에서 금액도 같은 문제가 생기므로 그때 함께 정한다(ROADMAP에 적음) |
| nit | 엔티티 주석 "틀리면 버그(500)"는 ①-d3 이후에 맞는 말이다 | 레슨 문서에 "지금은 과도기" 적음 |
| nit | `requireText`에 예외를 만드는 함수를 넘기는 설계 | 대안(catch 후 바꿔 던지기, 사유 반환)보다 단순하다는 평가. 그대로 |
| nit | 숨은 문자 테스트가 고정 문구를 확인하지 않는다 | `$.message` 확인 추가 |
| nit | 금액 헬퍼 주석이 ①-d를 가리킨다 | ①-d2로 |

## 바뀐 파일

- `src/main/java/com/pocketbank/shared/ErrorCode.java`
- `src/main/java/com/pocketbank/account/domain/AccountEntity.java`
- `src/main/java/com/pocketbank/channel/api/AccountController.java` (주석만)
- `src/test/java/com/pocketbank/account/domain/AccountEntityTest.java`
- `src/test/java/com/pocketbank/account/domain/AccountServiceTest.java`
- `src/test/java/com/pocketbank/channel/api/AccountControllerTest.java`
- `ROADMAP.md`, `docs/changes/04-withdrawal.md`

## 남은 작업

- ①-d2: 금액 거부는 400 `INVALID_AMOUNT`, 입금 후 잔액 한도 초과는 422 `BALANCE_LIMIT_EXCEEDED`. 거부 사유를 로그에 남길지 정한다
- ①-d3: 임시 처리기 삭제, `GlobalExceptionHandlerTest`의 업무 오류 예시를 `ACCOUNT_NOT_FOUND`로

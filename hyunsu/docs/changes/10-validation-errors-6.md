# 레슨 10 · ③-b 거부 사유 로그

- 범위: 요청을 거부한 이유를 추적 ID와 함께 로그에 남긴다. 응답은 지금처럼 code와 고정 문구만 내보내고, 입력값은 로그에 남기지 않는다
- 상태: 커밋 전
- 사용자 결정:
  - `BusinessException`에 내부 사유를 둔다.
  - 요청 검증 거부는 필드 이름과 제약 이름으로 남긴다.
  - 커밋 전 검토에서 사유를 자유 문자열 대신 `RejectReason` enum으로 바꿨다. 사유를 주지 않으면 `UNSPECIFIED`이고, 사유는 응답에 나가지 않는다.
  - 사유가 자기 `ErrorCode`를 갖는다. 그래서 `new BusinessException(RejectReason.AMOUNT_HAS_FRACTION)`만 쓰고, 코드와 사유가 어긋난 짝은 만들 수 없다.
- 파일:
  - 운영 4개: `RejectReason`(새 파일), `BusinessException`, `AccountEntity`(거부 7곳), `GlobalExceptionHandler`
  - 테스트 2개: `AccountControllerTest`, `BusinessExceptionTest`
  - 2~3개를 넘는 이유: 사유의 타입 하나를 바꾸면 그 타입을 쓰는 곳(정의, 예외, 던지는 곳, 로그)이 함께 바뀐다

---

## 실제 로그

```
INFO … [9a02…] … business error code=INVALID_AMOUNT reason=AMOUNT_HAS_FRACTION
INFO … [41c7…] … business error code=INVALID_OWNER_NAME reason=OWNER_NAME_FORBIDDEN_CHARACTER
INFO … [4b6e…] … business error code=INSUFFICIENT_BALANCE reason=UNSPECIFIED
INFO … [6f1c…] … validation rejected code=INVALID_AMOUNT violations=[amount:Positive]
INFO … [b310…] … validation rejected code=INVALID_ACCOUNT_NUMBER violations=[accountNumber:ValidAccountNumber]
INFO … [e8d2…] … request rejected status=400 exception=HttpMessageNotReadableException
```

- **전:** 로그에는 `business error code=INVALID_AMOUNT`만 남았다. 소수라서 거부됐는지, 0 이하였는지, 최댓값을 넘었는지 알 수 없었다. 요청 검증에 걸린 거부와 형식 오류는 로그가 없었다.
- **후:** 업무 오류는 던진 곳이 붙인 `RejectReason`을, 요청 검증은 "필드:제약"을, Spring 기본 4xx(깨진 JSON, 헤더 누락 등)는 예외 클래스 이름을 남긴다. 모두 추적 ID(③-a)와 같은 줄에 찍히고, 거부 한 건에 INFO 한 줄이다.

## 사유를 자유 문자열 대신 enum으로 (커밋 전 검토, 사용자 지정)

| 방식 | 입력값을 막는 방법 | 판단 |
|---|---|---|
| 자유 문자열 `"amount has fraction"` | 주석으로 정한 약속뿐이다. `"amount " + amount`도 컴파일된다 | 처음 구현 |
| **`RejectReason` enum** | 정해 둔 상수만 넘길 수 있어 입력값을 붙일 자리가 없다 | **채택** |
| Error Prone `@CompileTimeConstant String` | 컴파일 시점 상수만 허용한다 | 빌드 도구를 하나 더 들여야 한다. enum으로 충분하다 |
| **`RejectReason(ErrorCode)`: 사유가 자기 코드를 갖는다** | 입력값 차단은 enum과 같다. 여기에 `INVALID_AMOUNT` + `OWNER_NAME_TOO_LONG` 같은 어긋난 짝도 막는다 | **채택**(서브 에이전트 권장, 사용자 결정) |

- `ErrorCode`와 `RejectReason`은 역할이 다르다.
  - `ErrorCode`는 클라이언트와의 약속이라 응답에 실린다.
  - `RejectReason`은 운영자만 보는 값이라 로그에만 남는다.
  - 코드 하나에 사유가 여럿일 수 있다(`INVALID_AMOUNT`는 0 이하, 최댓값 초과, 소수). 사유 → 코드 방향으로만 정해 두었다.
- 생성자는 두 개다.
  - `BusinessException(ErrorCode)`: 기존과 같고, 사유는 `UNSPECIFIED`다.
  - `BusinessException(RejectReason)`: 코드는 사유가 정한다. `UNSPECIFIED`는 정한 코드가 없어 넣으면 거부하고(`IllegalArgumentException`), null도 거부한다(`NullPointerException`).
  - 4xx 검사는 두 생성자가 함께 지나는 private 생성자 한 곳에 있다.
- `UNSPECIFIED`의 코드는 null이다. 그래서 `RejectReason.errorCode()`는 패키지 밖에 열지 않는다. 대안은 사유를 nullable로 두고 `Optional`을 돌려주는 방식인데, 그러면 로그에 `Optional.empty`가 찍히고 처리기에서 변환을 해야 한다.
- `RejectReason`은 `ErrorCode`처럼 `shared`에 하나만 둔다. 도메인마다 enum을 따로 두거나 sealed interface로 나누는 방식은 모듈 경계를 강제할 때 다시 본다.

## 입력값을 남기지 않는 방법

- **업무 오류:** 사유는 enum 이름만 남긴다. 예외 메시지는 `ErrorCode`의 고정 문구다.
- **요청 검증:** 필드 이름과 제약 어노테이션 이름만 남긴다. 거부된 값(`rejectedValue`), 예외 메시지, `toString`은 찍지 않는다.
- **형식 오류:** 예외 클래스 이름만 남긴다. `HttpMessageNotReadableException`의 메시지에는 입력한 JSON 일부가 들어 있을 수 있다.
- **Spring 자체 로그:** 우리 처리기가 예외를 받으면 Spring 기본 처리기까지 가지 않는다. `DispatcherServlet`의 "Resolved […]" 로그는 메시지에 입력값이 들어 있을 수 있지만 DEBUG라 지금은 찍히지 않는다.
  - **함정:** 나중에 `logging.level.org.springframework.web=DEBUG`를 켜면 입력값이 샐 수 있다. 서브 에이전트 분석이고, 실제 출력은 확인하지 않았다.
- 로그 레벨은 INFO다. 업무 오류를 ERROR로 올리면 정상 거절이 장애 알림을 뒤덮는다(`ops-error-reporting`).

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java
index 38c32ce..8c0aa44 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java
@@ -3,6 +3,7 @@ package com.pocketbank.account.domain;
 import com.pocketbank.account.AccountStatus;
 import com.pocketbank.shared.BusinessException;
 import com.pocketbank.shared.ErrorCode;
+import com.pocketbank.shared.RejectReason;
 import jakarta.persistence.Column;
 import jakarta.persistence.Entity;
 import jakarta.persistence.EnumType;
@@ -67,22 +68,22 @@ class AccountEntity {
     // 공백만 있는 문자열은 DB 의 NOT NULL 로 못 막는다
     private static String normalizeOwnerName(String ownerName) {
         if (ownerName == null) {
-            throw new BusinessException(ErrorCode.INVALID_OWNER_NAME);
+            throw new BusinessException(RejectReason.OWNER_NAME_MISSING);
         }
         // 앞뒤 공백·줄바꿈·탭은 지운다(복사·붙여넣기로 흔히 붙는다). 그 뒤 가운데 남은 숨은 문자는 거부한다
         String trimmed = stripUnicodeSpaces(ownerName);
         if (trimmed.isEmpty()) {
-            throw new BusinessException(ErrorCode.INVALID_OWNER_NAME);
+            throw new BusinessException(RejectReason.OWNER_NAME_BLANK);
         }
         // 제어 문자(NUL 등)는 PostgreSQL 이 저장을 거부해 500 이 되고, 서식 문자(폭 없는 공백, ZWJ 등)·
         // 줄·문단 구분자·짝 없는 서로게이트는 보이지 않거나 깨진 글자로 저장된다
         // 서식 문자를 모두 거부하므로 ZWNJ 가 들어간 페르시아어 이름, 가족 이모지 시퀀스도 거부된다(의도한 결정)
         if (trimmed.codePoints().anyMatch(AccountEntity::isForbiddenChar)) {
-            throw new BusinessException(ErrorCode.INVALID_OWNER_NAME);
+            throw new BusinessException(RejectReason.OWNER_NAME_FORBIDDEN_CHARACTER);
         }
         // length() 는 이모지·확장 한자를 2로 센다. VARCHAR 와 같은 글자 수 기준으로 센다
         if (trimmed.codePointCount(0, trimmed.length()) > OWNER_NAME_MAX_LENGTH) {
-            throw new BusinessException(ErrorCode.INVALID_OWNER_NAME);
+            throw new BusinessException(RejectReason.OWNER_NAME_TOO_LONG);
         }
         return trimmed;
     }
@@ -202,16 +203,16 @@ class AccountEntity {
     // deposit·withdraw 는 이 값을 돌려준다. 원장에는 이 값을 적어 잔액과 원장이 같은 금액을 쓰게 한다
     private static BigDecimal requireWholeWon(BigDecimal amount) {
         if (amount == null || amount.signum() <= 0) {
-            throw new BusinessException(ErrorCode.INVALID_AMOUNT);
+            throw new BusinessException(RejectReason.AMOUNT_NOT_POSITIVE);
         }
         // setScale 보다 먼저 본다. 지수가 큰 값은 setScale 이 10 의 거듭제곱을 실제로 계산한다
         // (확인: 1E+2147483647 은 ArithmeticException, 1E+100000000 은 약 33초). compareTo 는 바로 끝난다
         if (amount.compareTo(MAX_BALANCE) > 0) {
-            throw new BusinessException(ErrorCode.INVALID_AMOUNT);
+            throw new BusinessException(RejectReason.AMOUNT_OVER_MAXIMUM);
         }
         BigDecimal stripped = amount.stripTrailingZeros();
         if (stripped.scale() > 0) {
-            throw new BusinessException(ErrorCode.INVALID_AMOUNT);
+            throw new BusinessException(RejectReason.AMOUNT_HAS_FRACTION);
         }
         return stripped.setScale(0);
     }
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/BusinessException.java b/hyunsu/src/main/java/com/pocketbank/shared/BusinessException.java
index d4b17b2..cc85eba 100644
--- a/hyunsu/src/main/java/com/pocketbank/shared/BusinessException.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/BusinessException.java
@@ -1,21 +1,44 @@
 package com.pocketbank.shared;
 
+import java.util.Objects;
+
 // 업무 규칙이 거부한 요청(계좌 없음, 잔액 부족 등). 클라이언트가 고칠 수 있는 4xx 만 담는다
 // RuntimeException 이어야 @Transactional 이 롤백한다. checked 예외는 기본적으로 롤백되지 않아 잔액만 바뀐 채 커밋될 수 있다
 public class BusinessException extends RuntimeException {
 
     private final ErrorCode errorCode;
+    private final RejectReason reason;
 
     public BusinessException(ErrorCode errorCode) {
+        this(errorCode, RejectReason.UNSPECIFIED);
+    }
+
+    public BusinessException(RejectReason reason) {
+        this(codeOf(reason), reason);
+    }
+
+    private BusinessException(ErrorCode errorCode, RejectReason reason) {
         super(errorCode.message());
         // 5xx 는 서버 장애라 예상 못 한 오류 처리기(ERROR 로그 + traceId)로 가야 한다
         if (!errorCode.status().is4xxClientError()) {
             throw new IllegalArgumentException("business error must be 4xx: " + errorCode);
         }
         this.errorCode = errorCode;
+        this.reason = reason;
+    }
+
+    private static ErrorCode codeOf(RejectReason reason) {
+        if (Objects.requireNonNull(reason) == RejectReason.UNSPECIFIED) {
+            throw new IllegalArgumentException("use BusinessException(ErrorCode) when there is no reason");
+        }
+        return reason.errorCode();
     }
 
     public ErrorCode errorCode() {
         return errorCode;
     }
+
+    public RejectReason reason() {
+        return reason;
+    }
 }
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java b/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
index 469c78e..7484a6e 100644
--- a/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
@@ -16,6 +16,7 @@ import org.springframework.http.HttpHeaders;
 import org.springframework.http.HttpStatusCode;
 import org.springframework.http.MediaType;
 import org.springframework.http.ResponseEntity;
+import org.springframework.validation.FieldError;
 import org.springframework.validation.ObjectError;
 import org.springframework.validation.method.ParameterValidationResult;
 import org.springframework.web.bind.MethodArgumentNotValidException;
@@ -34,7 +35,7 @@ class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
     // 없으면 아래 Exception 처리기로 떨어져 500 이 된다(테스트로 확인)
     @ExceptionHandler(BusinessException.class)
     ResponseEntity<Object> handleBusiness(BusinessException e) {
-        log.info("business error code={}", e.errorCode());
+        log.info("business error code={} reason={}", e.errorCode(), e.reason());
         return json(e.errorCode().status(), ApiResponse.failure(e.errorCode()));
     }
 
@@ -63,7 +64,10 @@ class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
         List<ErrorCode> codes = ex.getBindingResult().getAllErrors().stream()
                 .map(GlobalExceptionHandler::codeOf)
                 .toList();
-        return json(status, headers, ApiResponse.failure(ValidationCode.combine(codes)));
+        List<String> violations = ex.getBindingResult().getAllErrors().stream()
+                .map(GlobalExceptionHandler::describe)
+                .toList();
+        return validationFailure(status, headers, codes, violations);
     }
 
     @Override
@@ -74,15 +78,45 @@ class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
             return unexpected(ex, status, headers);
         }
         List<ErrorCode> codes = new ArrayList<>();
+        List<String> violations = new ArrayList<>();
         for (ParameterValidationResult result : ex.getParameterValidationResults()) {
             for (MessageSourceResolvable error : result.getResolvableErrors()) {
-                codes.add(
-                        error instanceof ObjectError objectError
-                                ? codeOf(objectError)
-                                : ValidationCode.of(result.unwrap(error, ConstraintViolation.class)));
+                if (error instanceof ObjectError objectError) {
+                    codes.add(codeOf(objectError));
+                    violations.add(describe(objectError));
+                } else {
+                    ConstraintViolation<?> violation = result.unwrap(error, ConstraintViolation.class);
+                    codes.add(ValidationCode.of(violation));
+                    violations.add(result.getMethodParameter().getParameterName() + ":" + constraintName(violation));
+                }
             }
         }
-        return json(status, headers, ApiResponse.failure(ValidationCode.combine(codes)));
+        return validationFailure(status, headers, codes, violations);
+    }
+
+    // 거부 사유를 로그에 남긴다(레슨 10 사용자 결정): 어느 필드가 어떤 제약을 어겼는지만. 거부된 값은 남기지 않는다(개인정보)
+    private static ResponseEntity<Object> validationFailure(
+            HttpStatusCode status, HttpHeaders headers, List<ErrorCode> codes, List<String> violations) {
+        ErrorCode code = ValidationCode.combine(codes);
+        log.info("validation rejected code={} violations={}", code, violations);
+        return json(status, headers, ApiResponse.failure(code));
+    }
+
+    // 예: amount:Positive. 제약 위반이 아닌 바인딩 오류는 Spring 이 붙인 오류 코드(typeMismatch 등)를 쓴다
+    private static String describe(ObjectError error) {
+        String target = error instanceof FieldError fieldError ? fieldError.getField() : error.getObjectName();
+        String constraint = error.contains(ConstraintViolation.class)
+                ? constraintName(error.unwrap(ConstraintViolation.class))
+                : error.getCode();
+        return target + ":" + constraint;
+    }
+
+    private static String constraintName(ConstraintViolation<?> violation) {
+        return violation
+                .getConstraintDescriptor()
+                .getAnnotation()
+                .annotationType()
+                .getSimpleName();
     }
 
     // 바인딩 오류에는 제약 위반이 아닌 것(타입 변환 실패 등)도 있다. 그건 형식 오류다. 제약 위반이 아닌데 꺼내면 예외가 나 500 이 된다
@@ -106,6 +140,11 @@ class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
         if (statusCode.is5xxServerError()) {
             return unexpected(ex, statusCode, headers);
         }
+        // 형식 오류(JSON 깨짐, 헤더 누락 등)도 왜 거부했는지 남긴다. 예외 메시지는 입력값을 담을 수 있어 클래스 이름만
+        log.info(
+                "request rejected status={} exception={}",
+                statusCode.value(),
+                ex.getClass().getSimpleName());
         return json(statusCode, headers, ApiResponse.failure(HttpErrorCodeMapper.toErrorCode(statusCode)));
     }
 
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/RejectReason.java b/hyunsu/src/main/java/com/pocketbank/shared/RejectReason.java
new file mode 100644
index 0000000..59f5389
--- /dev/null
+++ b/hyunsu/src/main/java/com/pocketbank/shared/RejectReason.java
@@ -0,0 +1,29 @@
+package com.pocketbank.shared;
+
+// 업무 오류의 내부 거부 사유. 로그에만 남고 응답에는 나가지 않는다(응답은 ErrorCode 뿐)
+// 자유 문자열이 아니라 enum 인 이유: 사유에 입력값(금액·이름·계좌번호)을 이어 붙이는 실수를 컴파일러가 막는다
+// 사유가 자기 ErrorCode 를 갖는다. 코드와 사유를 따로 받으면 어긋난 짝(INVALID_AMOUNT + OWNER_NAME_TOO_LONG)도 컴파일된다
+public enum RejectReason {
+    // 사유를 붙이지 않은 거부. 정한 코드가 없어 BusinessException(ErrorCode) 만 쓴다
+    UNSPECIFIED(null),
+
+    OWNER_NAME_MISSING(ErrorCode.INVALID_OWNER_NAME),
+    OWNER_NAME_BLANK(ErrorCode.INVALID_OWNER_NAME),
+    OWNER_NAME_FORBIDDEN_CHARACTER(ErrorCode.INVALID_OWNER_NAME),
+    OWNER_NAME_TOO_LONG(ErrorCode.INVALID_OWNER_NAME),
+
+    AMOUNT_NOT_POSITIVE(ErrorCode.INVALID_AMOUNT),
+    AMOUNT_OVER_MAXIMUM(ErrorCode.INVALID_AMOUNT),
+    AMOUNT_HAS_FRACTION(ErrorCode.INVALID_AMOUNT);
+
+    private final ErrorCode errorCode;
+
+    RejectReason(ErrorCode errorCode) {
+        this.errorCode = errorCode;
+    }
+
+    // UNSPECIFIED 면 null 이라 밖에 열지 않는다. BusinessException 만 쓴다
+    ErrorCode errorCode() {
+        return errorCode;
+    }
+}
```

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `AccountControllerTest` | 소수 금액과 숨은 문자가 든 이름으로 400을 확인한다. 그 요청의 추적 ID가 찍힌 로그 줄에 code와 `RejectReason`이 있는지 보고, 두 응답 본문에 `reason` 키도 사유 이름도 없는지, 출력 전체에 입력값이 없는지 확인한다. 이름의 보이는 부분은 다른 출력과 겹치지 않는 글자(`전용이름`)로 골랐다 |
| `AccountControllerTest` | 잔액 부족 로그에 `reason=UNSPECIFIED`가 남는지 본다. 기존 추적 ID 대조는 그대로 둔다 |
| `AccountControllerTest` | 음수 금액은 `amount:Positive`, 잘못된 경로 계좌번호는 `accountNumber:ValidAccountNumber`, 깨진 JSON은 `request rejected status=400 exception=HttpMessageNotReadableException`이 남는지 보고, 출력 전체에 입력값이 없는지 확인한다 |
| `AccountControllerTest` | 헬퍼 `lineWith`는 그 추적 ID의 거부 로그가 정확히 한 줄인지 확인한다. 같은 거부가 두 번 찍히는 회귀를 잡는다 |
| `BusinessExceptionTest` | 코드만으로 만들면 사유가 `UNSPECIFIED`인지, 사유로 만들면 코드를 사유가 정하는지, 사유 생성자에 `UNSPECIFIED`나 null을 넣으면 거부하는지 확인한다. 모든 사유(`UNSPECIFIED` 제외)로 업무 오류를 만들 수 있는지도 본다(`@EnumSource`). 사유를 추가하면서 5xx 코드를 붙이는 실수를 잡는다 |

- 테스트 입력값은 추적 ID(UUID)에 우연히 나올 수 없는 모양으로 골랐다(`.`이 들어가거나 하이픈이 이어진다). `-777` 같은 값은 UUID 한 덩어리가 `777…`로 시작하면 "로그에 입력값이 있다"로 거짓 실패한다(서브 에이전트 지적).

## 검증

- **재현 → 수정:**
  - 처음: 로그에 사유가 없었고(code만), 요청 검증 거부는 로그 자체가 없었다. 문자열 사유를 넣자 통과했다.
  - enum 전환: 테스트를 먼저 바꿨더니 `reason=amount has fraction`과 `reason=-`로 2건이 실패했다. enum으로 바꾸자 통과했다. 거부 한 건에 로그 한 줄이라는 검사는 바꾸기 전에도 통과했다(중복 로그 없음).
- 사유가 코드를 갖게 바꿀 때는 생성자 모양 자체가 바뀌어서, 테스트를 먼저 고치자 컴파일 오류(`RejectReason cannot be converted to ErrorCode`)가 났다. 구현하자 통과했다.
- **`./gradlew check`:** 종료 코드 0, 테스트 461개 통과
- **서브 에이전트 검증:** 세 번 했다. 문자열 사유 때(첫 시도는 네트워크 오류로 끊겨 다시 돌렸다), enum으로 바꾼 뒤, 사유가 코드를 갖게 한 뒤. 마지막 검증에서 `new BusinessException(` 호출부를 모두 확인했다. 다른 곳은 모두 `(ErrorCode)` 생성자를 그대로 써서 깨지는 곳이 없다.

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음. 사유 경로로 입력값이 로그에 들어갈 길은 enum으로 막혔고, 응답에는 사유가 실리지 않는다 | — |
| SHOULD IMPROVE | 응답 확인이 사유 이름 일부(`FRACTION`)에 기대고 있었고, 이름 오류 응답은 확인하지 않았다 | `reason` 키와 사유 이름이 없는지 두 응답 모두 확인 |
| SHOULD IMPROVE | 숨은 문자 확인을 `홍\u200B길동`으로 했다. 로거가 폭 없는 공백을 지우면 그대로 통과한다 | 보이는 글자 `전용이름`으로 확인 |
| SHOULD IMPROVE | 거부 응답의 상태 코드를 확인하지 않았다 | 400 확인 추가 |
| SHOULD IMPROVE | 사유가 `ErrorCode`와 어긋나도(`INVALID_AMOUNT` + `OWNER_NAME_TOO_LONG`) 컴파일된다 | 사용자 결정으로 사유가 코드를 갖게 했다 |
| SHOULD IMPROVE | (세 번째 검증) 같은 설명이 테스트 주석과 enum 주석에 겹친다. "코드 하나에 사유가 여럿" 주석은 상수 목록을 다시 적은 말이다 | 지웠다 |
| SHOULD IMPROVE | (처음 검증) 테스트 입력값 `-777`이 UUID와 우연히 겹칠 수 있다. 계좌번호 거부와 형식 오류의 로그 테스트가 없었다 | 반영 |
| ALTERNATIVE | 검증 오류의 codes와 violations를 `ValidationIssue(ErrorCode, String)` record 하나로 | 아래 비교 |
| ALTERNATIVE | 도메인별 사유 enum, sealed interface | 모듈 경계를 강제할 때 다시 본다. 지금은 `ErrorCode`와 같은 자리에 하나 |
| DEFER | 사유 없는 거부가 남아 있어 로그에 `UNSPECIFIED`로 찍힌다. 커서 4곳(`INVALID_CURSOR`)은 응답에서 나누지 않는 게 맞지만(위조 힌트) 로그에서 나누면 위조 탐지에 쓸모가 크다 | 다음 후보 |
| DEFER | `RejectReason`이 `shared`에 하나라 모듈이 늘면 모든 사유가 한 파일에 모인다. 다른 모듈이 사유를 쓰기 시작하면 sealed interface + 모듈별 enum을 검토한다 | 그때 |
| DEFER | `BusinessException`은 정상 거부인데 매번 스택 트레이스를 만든다. `super(msg, null, false, false)`로 끌 수 있다. 효과는 측정하지 않았다 | 성능 레슨에서 |
| DEFER | `FieldError.getField()`는 지금 DTO가 단순 필드라 안전하다. `Map`이나 목록 필드에 `@Valid`를 걸면 필드 경로에 입력 키가 들어간다 | 그런 DTO가 생길 때 |
| KEEP | INFO 레벨, 거부 한 건에 로그 한 줄, `UNSPECIFIED` 기본값과 `requireNonNull`, `RejectReason` 하나를 `shared`에 | — |

### `ValidationIssue` record 비교 (사용자 지정 검토)

```java
// 대안
private record ValidationIssue(ErrorCode code, String violation) {}
List<ValidationIssue> issues = errors.stream().map(e -> new ValidationIssue(codeOf(e), describe(e))).toList();
// validationFailure 안에서 다시 둘로 푼다
ErrorCode code = ValidationCode.combine(issues.stream().map(ValidationIssue::code).toList());
log.info("... violations={}", issues.stream().map(ValidationIssue::violation).toList());
```

- **장점:** `getAllErrors()`를 한 번만 돈다. 리스트 두 개에 나란히 넣는 곳에서 짝이 어긋날 수 없다.
- **유지한 이유:** 짝을 지어서 쓰는 곳이 없다. 코드는 `combine()`이, 위반 목록은 로그가 서로 따로 쓴다. record를 만들어도 바로 다시 두 리스트로 푼다. 타입이 하나 늘고 줄 수는 그대로다. → **KEEP**
- **바꿀 시점:** 위반마다 어떤 코드로 판정됐는지(`amount:Positive→INVALID_AMOUNT`) 로그에 남기고 싶을 때. `combine()`이 무엇을 골랐는지 추적하려면 그 짝이 필요하다.

## 다음 묶음(④ Sentry)에서 볼 것 (사용자 지정)

예상 못 한 오류(500)를 보낼 때 개인정보가 섞일 수 있는 곳을 하나씩 확인한다.

- 예외 메시지: SQL 오류 메시지에 바인딩 값이 들어갈 수 있다
- 원인 예외: cause 체인 안쪽 예외의 메시지
- 요청 정보: URL 경로의 계좌번호, 본문, 헤더, 쿠키, IP
- Breadcrumb: SDK가 자동으로 모으는 로그 기록과 HTTP 기록

구조화된 JSON 로그는 레슨 24에서 검토한다(사용자 결정).

## 바뀐 파일

```
 M ROADMAP.md
 M docs/changes/10-validation-errors.md
 M src/main/java/com/pocketbank/account/domain/AccountEntity.java
 M src/main/java/com/pocketbank/shared/BusinessException.java
 M src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
 M src/test/java/com/pocketbank/channel/api/AccountControllerTest.java
 M src/test/java/com/pocketbank/shared/BusinessExceptionTest.java
?? docs/changes/10-validation-errors-6.md
?? src/main/java/com/pocketbank/shared/RejectReason.java
```

## 남은 작업

- ④ Sentry: 예상 못 한 오류만, 개인정보 제외, 추적 ID. SDK를 넣고 DSN이 없으면 전송하지 않는다(사용자 결정)

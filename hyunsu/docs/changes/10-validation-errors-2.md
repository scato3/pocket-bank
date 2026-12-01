# 레슨 10 · ②-a 검증 오류 코드 통일 (제약 payload)

- 범위: 같은 잘못된 값이면 요청 검증이 거부하든 엔티티가 거부하든 같은 오류 코드. 경로의 계좌번호 형식은 ②-b
- 상태: 커밋 전
- 사용자 결정: 제약의 `payload`에 코드를 단다 / 레슨 4 결정: 컨트롤러 검증과 엔티티 검증은 둘 다 두고 매핑만 바꾼다
- 파일: 운영 3개(새 `ValidationCode`, `GlobalExceptionHandler`, `AccountController`), 테스트 1개(`AccountControllerTest`)

---

## 무엇이 바뀌나 (API 계약 변경)

| 입력 | 전 | 후 | 거부하는 곳 |
|---|---|---|---|
| 금액 없음(`{}`, `null`) | `INVALID_REQUEST` | `INVALID_REQUEST` | 요청 검증 `@NotNull` |
| 금액 0·음수 | `INVALID_REQUEST` | **`INVALID_AMOUNT`** | 요청 검증 `@Positive` |
| 금액 소수·최댓값 초과 | `INVALID_AMOUNT` | `INVALID_AMOUNT` | 엔티티 |
| 예금주 이름 없음 | `INVALID_REQUEST` | `INVALID_REQUEST` | 요청 검증 `@NotNull` |
| 이름 빈 값·공백·전각 공백·50자 초과 | `INVALID_REQUEST` | **`INVALID_OWNER_NAME`** | 요청 검증 `@NotBlank`·`@Size` |
| 이름에 숨은 문자 | `INVALID_OWNER_NAME` | `INVALID_OWNER_NAME` | 엔티티 |
| 위반이 여럿이고 코드가 다름(예: 받는 계좌 공백 + 금액 0) | `INVALID_REQUEST` | `INVALID_REQUEST` | — |

클라이언트가 보는 코드가 "어디서 거부했나"가 아니라 "무엇이 틀렸나"로 정해진다. 아직 외부 배포 전이라 지금 바꾼다. 이름 규칙(빈 값)은 ROADMAP에 금액만 적혀 있었지만 같은 원칙이라 함께 맞췄다.

## 설계

- **payload:** Bean Validation 표준 기능. `@Positive(payload = InvalidAmount.class)`처럼 제약 옆에 코드가 보인다. payload가 없는 제약(`@NotNull` 등)은 형식 오류 `INVALID_REQUEST`.
- **두 처리기:** 본문만 검증하는 메서드(개설)는 `MethodArgumentNotValidException`, 매개변수 제약이 있는 메서드(멱등키 `@Pattern`이 붙은 입금·출금·이체)는 Spring이 메서드 검증으로 바꿔 `HandlerMethodValidationException`으로 온다. 둘 다 위반한 제약의 payload로 코드를 정한다(Spring 7.0 소스로 확인: 본문 오류도 메서드 검증 결과에 `FieldError`로 들어 있다).
- **섞이면 `INVALID_REQUEST`:** 빠진 값부터 고쳐야 나머지를 판단할 수 있다. 이름이 없으면 `@NotNull`과 `@NotBlank`가 함께 위반돼 이 규칙으로 `INVALID_REQUEST`가 된다. 그래서 `@NotNull`은 겹쳐 보여도 지우지 않는다(주석).
- **제약 위반이 아닌 바인딩 오류**(타입 변환 실패 등)는 `INVALID_REQUEST`. 위반이 아닌데 꺼내면 예외가 나 500이 된다.
- **반환값 검증 실패:** Spring이 500으로 정한다(서버 버그). 요청 오류 코드로 덮지 않고 예상 못 한 오류(ERROR 로그 + traceId)로 보낸다. 지금은 반환값 제약이 없어 드러나지 않았던 경로다(서브 에이전트 지적).

```java
package com.pocketbank.shared;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Payload;
import java.util.Collection;
import java.util.Set;

// 요청 검증(Bean Validation) 위반을 오류 코드로 옮긴다(레슨 10 사용자 결정: 제약의 payload 에 코드를 단다)
// 같은 잘못된 값이면 요청 검증이 거부하든 엔티티가 거부하든 같은 코드다. 예: 금액 0 은 @Positive, 소수는 엔티티가 거부하지만 둘 다 INVALID_AMOUNT
// payload 가 없는 제약(필수값 @NotNull 등)은 형식 오류 INVALID_REQUEST 다
public final class ValidationCode {

    private ValidationCode() {}

    public interface InvalidAmount extends Payload {}

    public interface InvalidOwnerName extends Payload {}

    static ErrorCode of(ConstraintViolation<?> violation) {
        Set<Class<? extends Payload>> payload =
                violation.getConstraintDescriptor().getPayload();
        if (payload.contains(InvalidAmount.class)) {
            return ErrorCode.INVALID_AMOUNT;
        }
        if (payload.contains(InvalidOwnerName.class)) {
            return ErrorCode.INVALID_OWNER_NAME;
        }
        return ErrorCode.INVALID_REQUEST;
    }

    // 위반이 여럿이고 코드가 서로 다르면 INVALID_REQUEST 다. 형식 오류(빠진 값)를 먼저 고쳐야 나머지를 판단할 수 있다
    // 예: 예금주 이름이 없으면 @NotNull(INVALID_REQUEST)과 @NotBlank(INVALID_OWNER_NAME)가 함께 위반된다
    static ErrorCode combine(Collection<ErrorCode> codes) {
        Set<ErrorCode> distinct = Set.copyOf(codes);
        return distinct.size() == 1 ? distinct.iterator().next() : ErrorCode.INVALID_REQUEST;
    }
}
```

| 다른 방식 | 판단 |
|---|---|
| 처리기에 (필드, 제약) → 코드 표 | DTO는 그대로지만 필드 이름을 문자열로 맞춰야 해 이름이 바뀌면 조용히 어긋난다 |
| `message`에 코드 이름 | `message`는 사람이 읽는 문구 자리라 용도가 섞이고 오타는 실행해야 드러난다 |
| 이름에 null을 통과시키는 제약(`@Pattern(".*\\S.*", payload = …)`)으로 바꿔 "섞이면" 규칙에 기대지 않기 | 금액(`@Positive`는 null을 통과시킨다)은 이미 이 모양이다. 이름은 `@NotBlank`가 전각 공백까지 거부해 그대로 둔다 |

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java b/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
index 4e265f6..4904da2 100644
--- a/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
+++ b/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
@@ -6,6 +6,8 @@ import com.pocketbank.account.AccountStatus;
 import com.pocketbank.account.IdempotencyKey;
 import com.pocketbank.account.TransactionPage;
 import com.pocketbank.shared.ApiResponse;
+import com.pocketbank.shared.ValidationCode.InvalidAmount;
+import com.pocketbank.shared.ValidationCode.InvalidOwnerName;
 import jakarta.validation.Valid;
 import jakarta.validation.constraints.Max;
 import jakarta.validation.constraints.Min;
@@ -128,17 +130,28 @@ class AccountController {
         return ApiResponse.success(TransactionsResponse.from(page, nextCursor));
     }
 
-    record OpenAccountRequest(@NotBlank @Size(max = 50) String ownerName) {}
+    // 이름이 없으면 형식 오류, 비었거나 길면 엔티티의 숨은 문자 거부와 같은 INVALID_OWNER_NAME 이다(ValidationCode)
+    // @NotNull 은 @NotBlank 와 겹쳐 보여도 지우지 않는다. 빠진 값이 둘을 함께 위반해야 형식 오류(INVALID_REQUEST)가 된다
+    record OpenAccountRequest(
+            @NotNull @NotBlank(payload = InvalidOwnerName.class) @Size(max = 50, payload = InvalidOwnerName.class)
+            String ownerName) {}
 
     // 아래 요청 모두 소수·최댓값은 계정계 엔티티 규칙이 거부한다(INVALID_AMOUNT). 여기서 같은 규칙을 다시 쓰지 않는다
+    // 0 이하는 여기서 거부하지만 코드는 엔티티와 같은 INVALID_AMOUNT 다(ValidationCode)
     // 입금·출금은 모양이 같아도 따로 둔다. 한쪽에 필드를 더할 때 다른 API 계약이 함께 바뀌지 않는다
-    record DepositRequest(@NotNull @Positive BigDecimal amount) {}
+    record DepositRequest(
+            @NotNull @Positive(payload = InvalidAmount.class)
+            BigDecimal amount) {}
 
-    record WithdrawalRequest(@NotNull @Positive BigDecimal amount) {}
+    record WithdrawalRequest(
+            @NotNull @Positive(payload = InvalidAmount.class)
+            BigDecimal amount) {}
 
     record TransferRequest(
             @NotBlank String toAccountNumber,
-            @NotNull @Positive BigDecimal amount) {}
+
+            @NotNull @Positive(payload = InvalidAmount.class)
+            BigDecimal amount) {}
 
     // 계정계 결과를 그대로 내보내지 않고 API 전용 형식으로 옮긴다. 계정계 결과가 바뀌어도 API 응답은 따로 관리한다
     // enum 도 API 전용을 둔다. 계정계 enum 을 그대로 실으면 계정계에서 상수 이름을 바꿀 때 JSON 값이 함께 바뀐다
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java b/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
index b18ae3d..d02708a 100644
--- a/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
@@ -1,18 +1,26 @@
 package com.pocketbank.shared;
 
+import jakarta.validation.ConstraintViolation;
 import java.sql.SQLException;
+import java.util.ArrayList;
+import java.util.List;
 import java.util.Map;
 import java.util.UUID;
 import org.slf4j.Logger;
 import org.slf4j.LoggerFactory;
+import org.springframework.context.MessageSourceResolvable;
 import org.springframework.dao.PessimisticLockingFailureException;
 import org.springframework.http.HttpHeaders;
 import org.springframework.http.HttpStatusCode;
 import org.springframework.http.MediaType;
 import org.springframework.http.ResponseEntity;
+import org.springframework.validation.ObjectError;
+import org.springframework.validation.method.ParameterValidationResult;
+import org.springframework.web.bind.MethodArgumentNotValidException;
 import org.springframework.web.bind.annotation.ExceptionHandler;
 import org.springframework.web.bind.annotation.RestControllerAdvice;
 import org.springframework.web.context.request.WebRequest;
+import org.springframework.web.method.annotation.HandlerMethodValidationException;
 import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;
 
 @RestControllerAdvice
@@ -45,6 +53,43 @@ class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
         return unexpected(e, ErrorCode.INTERNAL_ERROR.status(), new HttpHeaders());
     }
 
+    // 요청 검증 위반은 위반한 제약에 단 코드로 답한다(ValidationCode). 본문(@Valid)이면 첫 번째, 매개변수 제약(@Pattern 등)이
+    // 있는 메서드면 두 번째 예외로 온다(Spring 이 메서드 검증으로 바꾼다)
+    @Override
+    protected ResponseEntity<Object> handleMethodArgumentNotValid(
+            MethodArgumentNotValidException ex, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
+        List<ErrorCode> codes = ex.getBindingResult().getAllErrors().stream()
+                .map(GlobalExceptionHandler::codeOf)
+                .toList();
+        return json(status, headers, ApiResponse.failure(ValidationCode.combine(codes)));
+    }
+
+    @Override
+    protected ResponseEntity<Object> handleHandlerMethodValidationException(
+            HandlerMethodValidationException ex, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
+        // 반환값 검증 실패는 Spring 이 500 으로 정한다(서버 버그). 요청 오류 코드로 덮지 않고 예상 못 한 오류로 처리한다
+        if (status.is5xxServerError()) {
+            return unexpected(ex, status, headers);
+        }
+        List<ErrorCode> codes = new ArrayList<>();
+        for (ParameterValidationResult result : ex.getParameterValidationResults()) {
+            for (MessageSourceResolvable error : result.getResolvableErrors()) {
+                codes.add(
+                        error instanceof ObjectError objectError
+                                ? codeOf(objectError)
+                                : ValidationCode.of(result.unwrap(error, ConstraintViolation.class)));
+            }
+        }
+        return json(status, headers, ApiResponse.failure(ValidationCode.combine(codes)));
+    }
+
+    // 바인딩 오류에는 제약 위반이 아닌 것(타입 변환 실패 등)도 있다. 그건 형식 오류다. 제약 위반이 아닌데 꺼내면 예외가 나 500 이 된다
+    private static ErrorCode codeOf(ObjectError error) {
+        return error.contains(ConstraintViolation.class)
+                ? ValidationCode.of(error.unwrap(ConstraintViolation.class))
+                : ErrorCode.INVALID_REQUEST;
+    }
+
     // 요청 검증(400)·없는 경로(404)·지원하지 않는 메서드(405) 같은 Spring 기본 예외는 부모 클래스를 거쳐 여기로 온다
     // 상태 코드와 헤더(405 의 Allow 등)는 Spring 이 정한 값을 그대로 쓰고 본문만 바꾼다
     // Spring 이 만든 본문(ProblemDetail)은 버린다. detail·instance 에 요청 경로(계좌번호)가 실린다(테스트로 확인)
```

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `AccountControllerTest` | 입금·출금·이체 금액 0·음수 → `INVALID_AMOUNT`, 없음 → `INVALID_REQUEST` / 이름 빈 값·공백·50자 초과·전각 공백 → `INVALID_OWNER_NAME`, 없음 → `INVALID_REQUEST` / 받는 계좌 공백 + 금액 0 → `INVALID_REQUEST`(섞이면 형식 오류) |

## 검증

- **재현 → 수정:** 기대값을 먼저 바꿔 10개 실패(0·음수가 `INVALID_REQUEST`, 빈 이름이 `INVALID_REQUEST`) → payload 매핑 → 통과
- **`./gradlew check --rerun-tasks`:** 종료 코드 0, 테스트 395개 통과

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음 | — |
| SHOULD IMPROVE | 메서드 검증 처리기가 원래 경로의 5xx 분기를 건너뛰어, 반환값 검증 실패(500)가 ERROR 로그·traceId 없이 `INVALID_REQUEST`로 나간다 | 5xx면 예상 못 한 오류로 |
| SHOULD IMPROVE | `@NotNull`이 `@NotBlank`와 중복처럼 보여 지우면 코드가 바뀐다 | 주석 |
| SHOULD IMPROVE | 같은 입력의 응답 코드가 바뀐 API 계약 변경 기록 | 위 표 |
| ALTERNATIVE | 위 표 | — |
| DEFER | 검증 거부 로그 없음(전에도 없었다) | ③ 거부 사유 로그에서 |
| KEEP | 마커를 `shared`에(처리기가 `shared`에 있고 `shared`는 `channel`을 모른다), 섞이면 `INVALID_REQUEST`, 기존 400(`size`, 멱등키, 받는 계좌번호)은 그대로 | — |

## 바뀐 파일

```
 M src/main/java/com/pocketbank/channel/api/AccountController.java
 M src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
 M src/test/java/com/pocketbank/channel/api/AccountControllerTest.java
?? src/main/java/com/pocketbank/shared/ValidationCode.java
 M ROADMAP.md
 M docs/changes/10-validation-errors.md
?? docs/changes/10-validation-errors-2.md
```

## 남은 작업

②-b 경로의 계좌번호 형식 검증 → ③ traceId + 거부 사유 로그 → ④ Sentry

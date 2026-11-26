# 레슨 4 · ①-a 전역 오류 처리기 (ApiResponse)

- 범위: 오류 응답을 `ApiResponse`(`code`·`message`·`data`) 한 형식으로 만들고, 예상 못 한 오류는 500 + `traceId`로 응답한다. 응답에 요청 경로(계좌번호)가 실리지 않게 한다. 성공 응답 감싸기, `BusinessException`, 없는 계좌 404는 ①-b에서, 임시 처리기 제거는 ①-c에서 한다
- 검증: `./gradlew check` 종료 코드 0, 테스트 113개 통과
- 상태: 커밋 전
- 형식 결정: 처음에는 RFC 9457 `ProblemDetail`로 만들었다. 사용자 요청으로 `ApiResponse` 봉투로 바꿨다. 실패해도 HTTP 상태는 4xx·5xx를 그대로 쓰고, `code`는 문자열이다. ROADMAP 결정 5번을 함께 고쳤다. `java-spring-rules`의 `api-problem-detail` 중 응답 형식 부분은 이 프로젝트에서 따르지 않는다. 고정 `code`, 상세 내용 숨기기, 5xx의 `traceId`는 그대로 지킨다

```json
// 성공 (①-b부터 컨트롤러에 적용)
{ "code": "SUCCESS", "message": "success", "data": { "accountNumber": "100-0000000001", "balance": 10000 } }
// 업무 오류 (② 이후)
{ "code": "INSUFFICIENT_BALANCE", "message": "잔액이 부족합니다", "data": null }
// 예상 못 한 오류
{ "code": "INTERNAL_ERROR", "message": "일시적인 오류가 발생했습니다", "data": { "traceId": "3276008f-..." } }
```

실패 응답의 `data`는 `{}`가 아니라 `null`이다. 프론트엔드 타입을 `data: T | null`로 두면 실패 응답을 `T`로 잘못 읽지 않는다.

---

## 1. `src/main/java/com/pocketbank/shared/ApiResponse.java` (새 파일)

```diff
+++ b/src/main/java/com/pocketbank/shared/ApiResponse.java
@@ -0,0 +1,18 @@
+package com.pocketbank.shared;
+
+// 성공·실패 모두 같은 모양으로 응답한다. 클라이언트는 code 로 분기하고, 성공·실패 자체는 HTTP 상태 코드로도 알 수 있다
+// 실패의 data 는 보통 null 이다. 추가 정보가 있을 때만 싣는다(예상 못 한 오류의 traceId)
+public record ApiResponse<T>(String code, String message, T data) {
+
+    public static <T> ApiResponse<T> success(T data) {
+        return new ApiResponse<>("SUCCESS", "success", data);
+    }
+
+    public static ApiResponse<Void> failure(ErrorCode errorCode) {
+        return failure(errorCode, null);
+    }
+
+    public static <T> ApiResponse<T> failure(ErrorCode errorCode, T data) {
+        return new ApiResponse<>(errorCode.name(), errorCode.message(), data);
+    }
+}
```

**왜:**
- 성공과 실패가 같은 모양이면 프론트엔드는 응답 처리 코드를 하나로 쓸 수 있다.
- 실패의 `data`에는 추가 정보가 있을 때만 값을 넣는다. 지금은 예상 못 한 오류의 `traceId` 하나다.
- `shared` 모듈 루트 패키지에 `public`으로 둔다. 채널계 컨트롤러가 ①-b에서 쓴다.

## 2. `src/main/java/com/pocketbank/shared/ErrorCode.java` (새 파일)

```diff
+++ b/src/main/java/com/pocketbank/shared/ErrorCode.java
@@ -0,0 +1,27 @@
+package com.pocketbank.shared;
+
+import org.springframework.http.HttpStatus;
+
+// 클라이언트는 문구가 아니라 이 이름(code)으로 분기한다. 그래서 이름은 한 번 내보내면 바꾸지 않는다
+public enum ErrorCode {
+    INVALID_REQUEST(HttpStatus.BAD_REQUEST, "요청 형식이 올바르지 않습니다"),
+    NOT_FOUND(HttpStatus.NOT_FOUND, "요청한 API 가 없습니다"),
+    METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "지원하지 않는 요청 방식입니다"),
+    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "일시적인 오류가 발생했습니다");
+
+    private final HttpStatus status;
+    private final String message;
+
+    ErrorCode(HttpStatus status, String message) {
+        this.status = status;
+        this.message = message;
+    }
+
+    public HttpStatus status() {
+        return status;
+    }
+
+    public String message() {
+        return message;
+    }
+}
```

**왜:**
- 클라이언트는 바뀔 수 있는 문구 대신, 한 번 내보내면 바꾸지 않는 `code`로 분기한다.
- 지금은 Spring 기본 오류(400·404·405)와 500만 있다. `ACCOUNT_NOT_FOUND`·`INSUFFICIENT_BALANCE`는 처음 던지는 묶음에서 추가한다.

## 3. `src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java` (새 파일)

```diff
+++ b/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
@@ -0,0 +1,69 @@
+package com.pocketbank.shared;
+
+import java.util.Map;
+import java.util.UUID;
+import org.slf4j.Logger;
+import org.slf4j.LoggerFactory;
+import org.springframework.http.HttpHeaders;
+import org.springframework.http.HttpStatusCode;
+import org.springframework.http.MediaType;
+import org.springframework.http.ResponseEntity;
+import org.springframework.web.bind.annotation.ExceptionHandler;
+import org.springframework.web.bind.annotation.RestControllerAdvice;
+import org.springframework.web.context.request.WebRequest;
+import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;
+
+@RestControllerAdvice
+class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
+
+    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);
+
+    // 처리기가 없으면 예외가 서블릿 밖으로 나가 Spring Boot 기본 오류 응답이 된다
+    @ExceptionHandler(Exception.class)
+    ResponseEntity<Object> handleUnexpected(Exception e) {
+        return unexpected(e, ErrorCode.INTERNAL_ERROR.status(), new HttpHeaders());
+    }
+
+    // 요청 검증(400)·없는 경로(404)·지원하지 않는 메서드(405) 같은 Spring 기본 예외는 부모 클래스를 거쳐 여기로 온다
+    // 상태 코드와 헤더(405 의 Allow 등)는 Spring 이 정한 값을 그대로 쓰고 본문만 바꾼다
+    // Spring 이 만든 본문(ProblemDetail)은 버린다. detail·instance 에 요청 경로(계좌번호)가 실린다(테스트로 확인)
+    @Override
+    protected ResponseEntity<Object> handleExceptionInternal(
+            Exception ex, Object body, HttpHeaders headers, HttpStatusCode statusCode, WebRequest request) {
+        ResponseEntity<Object> response = super.handleExceptionInternal(ex, body, headers, statusCode, request);
+        if (response == null) { // 응답이 이미 나갔다
+            return null;
+        }
+        // 경로에 없는 @PathVariable, 응답 JSON 변환 실패처럼 Spring 이 5xx 로 정한 것도 서버 버그다
+        if (statusCode.is5xxServerError()) {
+            return unexpected(ex, statusCode, headers);
+        }
+        return json(statusCode, headers, ApiResponse.failure(toErrorCode(statusCode)));
+    }
+
+    // 응답에는 고정 문구만 싣는다. 예외 메시지에 SQL·내부 값이 들어 있을 수 있다
+    // traceId 는 고객 문의 때 로그를 찾는 열쇠다. 지금은 오류마다 새로 만들고, 요청 전체를 잇는 추적 ID 는 레슨 10·24 에서 바꾼다
+    private static ResponseEntity<Object> unexpected(Exception e, HttpStatusCode statusCode, HttpHeaders headers) {
+        String traceId = UUID.randomUUID().toString();
+        log.error("unexpected error traceId={}", traceId, e);
+        return json(statusCode, headers, ApiResponse.failure(ErrorCode.INTERNAL_ERROR, Map.of("traceId", traceId)));
+    }
+
+    // Content-Type 을 정해 두지 않으면 Accept 에 맞춰 고르다가 실패한다
+    // (확인: Accept: text/plain 이면 이 처리기가 실패해 원래 예외가 서블릿 밖으로 나갔다)
+    private static ResponseEntity<Object> json(HttpStatusCode statusCode, HttpHeaders headers, Object body) {
+        return ResponseEntity.status(statusCode)
+                .headers(headers)
+                .contentType(MediaType.APPLICATION_JSON)
+                .body(body);
+    }
+
+    // 415·406 처럼 따로 코드를 두지 않은 4xx 는 HTTP 상태는 그대로 두고 code 만 묶는다
+    private static ErrorCode toErrorCode(HttpStatusCode statusCode) {
+        return switch (statusCode.value()) {
+            case 404 -> ErrorCode.NOT_FOUND;
+            case 405 -> ErrorCode.METHOD_NOT_ALLOWED;
+            default -> ErrorCode.INVALID_REQUEST;
+        };
+    }
+}
```

**왜:**
- `handleUnexpected`: 이 처리기가 없으면 예외가 서블릿 밖으로 나간다. 재현 테스트의 예외 메시지에는 `account_number = '100-1234567890'`이 든 SQL이 있었다. 응답에는 고정 문구와 `traceId`만 싣고, 원래 예외는 같은 `traceId`와 함께 ERROR 로그로 남긴다.
- `handleExceptionInternal`: 요청 검증 400, 없는 경로 404, 405 같은 Spring 기본 예외는 모두 부모 클래스를 거쳐 이 메서드로 온다. 상태 코드와 헤더(405의 `Allow`, 415의 `Accept`)는 그대로 쓰고 본문만 바꾼다. Spring이 만든 기본 본문에는 요청 경로가 실린다(404 `detail`: `"No static resource test/account/100-1234567890/deposits."`, `instance`: 요청 경로). 그래서 그 본문은 버린다.
- 5xx 분기: 경로에 없는 `@PathVariable`이나 응답 JSON 변환 실패는 Spring이 직접 500으로 처리한다. 이것도 서버 버그라 `traceId`와 ERROR 로그를 남긴다(검증 must-fix).
- `json()`: Content-Type을 정해 두지 않으면 Spring은 요청의 `Accept`에 맞춰 응답 형식을 고른다. `Accept: text/plain`이면 맞는 형식이 없어 처리기 자체가 실패했고, 원래 예외가 그대로 밖으로 나갔다.
- `ProblemDetail` 시절에는 `instance`를 막으려고 경로 틀을 만들고 중괄호를 인코딩했다. 봉투 형식에는 이 필드가 없어서 그 코드가 모두 빠졌다.

## 4. `src/main/resources/application.yml`

```diff
@@ -22,7 +22,3 @@ spring:
 
   flyway:
     locations: classpath:db/migration
-
-  mvc:
-    problemdetails:
-      enabled: true
```

**왜:** 이 설정은 `ResponseEntityExceptionHandler` 빈이 없을 때만 Spring 기본 `ProblemDetail` 처리기를 만든다. 이제 우리 처리기가 그 빈이라 효과가 없고, `ApiResponse`로 정한 결정과도 맞지 않아 지웠다.

## 5. `ROADMAP.md`

- 결정 5번(에러 처리): `ProblemDetail` → `ApiResponse` 봉투. HTTP 상태는 그대로, `code`는 문자열
- 레슨 4: 개념·통과 기준의 `ProblemDetail` 표기를 바꾸고, 묶음 목록(①-a ~ ③)과 미뤄 둔 것을 추가했다
- 레슨 10 통과 기준: "같은 `ProblemDetail` 형식" → "같은 `ApiResponse` 형식"

---

## 테스트 변경 (코드는 생략)

| 파일 | 바꾼 것 | 왜 |
|---|---|---|
| `GlobalExceptionHandlerTest.java` (새 파일) | `@WebMvcTest`와 일부러 예외를 던지는 테스트 전용 컨트롤러로 6가지를 확인한다. ① 예상 못 한 오류: 500, `INTERNAL_ERROR`, 고정 문구, UUID `traceId`. 응답에 SQL과 계좌번호가 없다 ② 요청 검증: 400, `INVALID_REQUEST`, 고정 문구, `data` null ③ 없는 경로: 404, `NOT_FOUND`, 계좌번호 없음 ④ 405: `Allow` 헤더가 그대로 ⑤ Spring 기본 500(`MissingPathVariable`)에도 `traceId`가 있다 ⑥ `Accept: text/plain`이어도 JSON으로 응답한다 | 실제 API로는 예상 못 한 오류를 일으키기 어렵다 |
| `AccountControllerTest.java` | 요청 검증 400 테스트 3개를 `code: INVALID_REQUEST` 확인으로 바꾸고 `expectInvalidRequest` 헬퍼를 추가했다. 엔티티 규칙 거부(숨은 문자, 소수, 없는 계좌)는 아직 임시 처리기의 `ProblemDetail`을 확인한다 | 요청 검증 오류는 이제 전역 처리기가 응답한다 |

## 재현 → 통과

- 처리기를 만들기 전
  - 예상 못 한 오류: 예외가 MockMvc 밖으로 나갔다(`ServletException`)
  - 400 응답의 `instance`가 `/test/accounts/100-1234567890`이었다
- `ProblemDetail`로 만들던 중에 두 번 실패했다
  - 경로 틀의 `{`로 `URISyntaxException`이 났다
  - `handleExceptionInternal`에서는 body가 아직 null이었다
  - 형식을 바꾸면서 둘 다 필요 없어졌다
- 형식을 바꿀 때 테스트를 먼저 새 형식으로 고쳤다. 기존 처리기로 4개가 모두 실패하는 것을 확인한 뒤 구현했고, 통과했다
- 검증 must-fix 재현
  - `MissingPathVariable` 500의 응답이 `"data":null`이어서 `traceId`가 없었다
  - `Accept: text/plain`이면 `ServletException`이 났다
  - 고친 뒤 둘 다 통과했다
- 바꾼 형식 때문에 `AccountControllerTest`의 요청 검증 테스트 6개가 `expected application/problem+json but was application/json`으로 실패했다. 새 형식에 맞게 고친 뒤 통과했다

## 서브 에이전트 검증

검증은 두 번 했다. 처음은 `ProblemDetail` 버전, 그다음은 `ApiResponse` 버전이다.

| # | 지적 | 반영 |
|---|---|---|
| 1 | (1차 must-fix) 없는 경로 404의 `detail`에 요청 경로가 실린다 | 테스트 ③. `ApiResponse` 버전에서는 Spring 본문을 버려서 해결 |
| 2 | (2차 must-fix) Spring 기본 예외가 5xx로 끝나면 `traceId`도 ERROR 로그도 없다 | 테스트 ⑤로 재현한 뒤 5xx 분기 추가 |
| 3 | `Accept`가 JSON이 아니면 실패 응답을 쓰지 못하고 처리기가 실패한다 | 테스트 ⑥으로 재현한 뒤 Content-Type을 JSON으로 고정 |
| 4 | 400 응답의 `message`를 검사하지 않아, 예외 메시지가 섞여 나가도 테스트가 못 잡는다 | 테스트 ②에 고정 문구 검사 추가 |
| 5 | `spring.mvc.problemdetails.enabled`가 효과도 없고 결정과 맞지 않다 | 삭제 |
| 6 | 처리기 맨 위 주석은 코드를 다시 적은 말이고, 사실과도 다르다(임시 처리기는 이 처리기를 거치지 않는다). 테스트 주석은 처리기 주석과 겹친다 | 둘 다 삭제 |
| 7 | MVC 밖에서 난 오류(필터 예외 등)는 Spring Boot `/error`로 가고, 그 응답의 `path`에 원래 경로가 실린다 | ROADMAP "미뤄 둔 것"에 적었다. 지금은 필터가 없다 |
| 8 | 클라이언트가 연결을 끊은 예외도 ERROR 로그로 남는다 | ROADMAP에 적었다. 레슨 10(Sentry)에서 거른다 |
| 9 | `log.error(..., e)`는 예외 메시지를 로그에 그대로 남긴다. 지금 운영 코드의 예외 메시지에는 계좌번호가 없다 | 변경 없음. 로그 마스킹은 레슨 10·11에서 다룬다 |
| 10 | 409·413 같은 4xx도 모두 `INVALID_REQUEST` 문구로 나간다 | 변경 없음. 업무 코드는 그 오류를 처음 던지는 묶음에서 추가한다 |

서브 에이전트가 탐침 테스트로 직접 확인한 것도 있다.
- 부모 클래스의 Spring 기본 예외 처리 18개가 모두 `handleExceptionInternal`을 거친다
- 415·503·409(`ResponseStatusException`) 응답이 `application/json`이고, 본문에 경로나 계좌번호가 없다
- `@ExceptionHandler(Exception.class)`가 이 기본 예외들을 가로채지 않는다

## 바뀐 파일

```
 M ROADMAP.md
 M src/main/resources/application.yml
 M src/test/java/com/pocketbank/channel/api/AccountControllerTest.java
?? docs/changes/04-withdrawal-1a.md
?? docs/changes/04-withdrawal.md
?? src/main/java/com/pocketbank/shared/ApiResponse.java
?? src/main/java/com/pocketbank/shared/ErrorCode.java
?? src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
?? src/test/java/com/pocketbank/shared/GlobalExceptionHandlerTest.java
```

코드 파일이 5개라 묶음 기준(2~3개)을 넘었다. 처리기 형식을 바꾸자 기존 `AccountControllerTest`가 깨져서 같은 묶음에서 고쳐야 했다. `ApiResponse`는 새 형식의 바탕이라 따로 떼지 않았다.

## 남은 작업

- ①-b: 성공 응답을 `ApiResponse.success()`로 감싼다(`$.balance` → `$.data.balance`). 채널계 `package-info`의 `allowedDependencies`에 `shared`를 추가한다 (→ `04-withdrawal-1b.md`)
- 이후 ①-c(`BusinessException`, 없는 계좌 404)와 ①-d(임시 처리기 제거)로 나눴다. 묶음당 코드 파일 수를 맞추기 위해서다
- ①-d: 엔티티의 입력 거부를 업무 오류로 바꾸고, `AccountController`의 임시 `IllegalArgumentException` 처리기를 지운다. 이 처리기는 아직 `ProblemDetail`로 응답하고, `instance`에 계좌번호가 실린다

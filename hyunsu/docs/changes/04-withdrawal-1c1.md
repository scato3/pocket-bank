# 레슨 4 · ①-c1 업무 오류의 틀 (BusinessException)

- 범위: 업무 규칙이 거부한 요청을 나타내는 `BusinessException`을 만들고, 전역 처리기가 `ErrorCode`에 정한 상태·코드로 응답하게 한다. 실제 서비스(없는 계좌)에 쓰는 건 ①-c2다
- 상태: 커밋 전
- 계획 변경: ROADMAP의 ①-c를 ①-c1(틀)과 ①-c2(없는 계좌 404)로 나눴다. 한 번에 하면 `ErrorCode`·`BusinessException`·처리기·`AccountService`와 테스트 3개를 함께 바꿔야 한다

```json
// 서비스가 throw new BusinessException(ErrorCode.ACCOUNT_NOT_FOUND) 를 던지면 (①-c2)
// HTTP 404
{ "code": "ACCOUNT_NOT_FOUND", "message": "계좌를 찾을 수 없습니다", "data": null }
```

---

## 1. `src/main/java/com/pocketbank/shared/BusinessException.java` (새 파일)

```diff
@@ -0,0 +1,21 @@
+package com.pocketbank.shared;
+
+// 업무 규칙이 거부한 요청(계좌 없음, 잔액 부족 등). 클라이언트가 고칠 수 있는 4xx 만 담는다
+// RuntimeException 이어야 @Transactional 이 롤백한다. checked 예외는 기본적으로 롤백되지 않아 잔액만 바뀐 채 커밋될 수 있다
+public class BusinessException extends RuntimeException {
+
+    private final ErrorCode errorCode;
+
+    public BusinessException(ErrorCode errorCode) {
+        super(errorCode.message());
+        // 5xx 는 서버 장애라 예상 못 한 오류 처리기(ERROR 로그 + traceId)로 가야 한다
+        if (!errorCode.status().is4xxClientError()) {
+            throw new IllegalArgumentException("business error must be 4xx: " + errorCode);
+        }
+        this.errorCode = errorCode;
+    }
+
+    public ErrorCode errorCode() {
+        return errorCode;
+    }
+}
```

- 서비스는 HTTP를 모른다. 어떤 오류인지(`ErrorCode`)만 정해서 던지고, 상태 코드와 응답 모양은 처리기가 정한다
- `RuntimeException`인 이유: `@Transactional`은 기본적으로 unchecked 예외에만 롤백한다. checked 예외로 만들면 잔액을 바꾼 뒤 던져도 커밋될 수 있다
- 오류마다 하위 클래스를 만들지 않았다. 응답에 필요한 정보는 `ErrorCode` 하나로 충분하다
- 5xx `ErrorCode`로는 만들 수 없게 막았다. `new BusinessException(INTERNAL_ERROR)`가 통과하면 INFO 로그만 남고 `traceId`·ERROR 로그 없이 500이 나간다(서브 에이전트 지적)

## 2. `src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java`

```diff
@@ -18,6 +18,14 @@ class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
 
     private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);
 
+    // 예상한 실패라 INFO 로만 남긴다. ERROR 로 남기면 잔액 부족 같은 정상 거절이 장애 알림을 뒤덮는다
+    // 없으면 아래 Exception 처리기로 떨어져 500 이 된다(테스트로 확인)
+    @ExceptionHandler(BusinessException.class)
+    ResponseEntity<Object> handleBusiness(BusinessException e) {
+        log.info("business error code={}", e.errorCode());
+        return json(e.errorCode().status(), new HttpHeaders(), ApiResponse.failure(e.errorCode()));
+    }
+
     // 처리기가 없으면 예외가 서블릿 밖으로 나가 Spring Boot 기본 오류 응답이 된다
     @ExceptionHandler(Exception.class)
     ResponseEntity<Object> handleUnexpected(Exception e) {
```

- 업무 오류는 예상한 실패라 INFO로만 남긴다. ERROR로 남기면 잔액 부족 같은 정상 거절이 장애 알림을 뒤덮는다. 나중에 Sentry를 붙여도(레슨 10) 이 처리기를 거치는 오류는 보내지 않는다
- 로그에는 `code`만 남긴다. 요청 경로·본문(계좌번호)은 남기지 않는다
- 같은 처리기 안에서는 예외 계층에서 더 가까운 처리기가 선택된다. `BusinessException`은 `Exception.class`보다 가까워 이 처리기로 온다

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `GlobalExceptionHandlerTest` | 테스트 컨트롤러에 `BusinessException(ErrorCode.NOT_FOUND)`를 던지는 엔드포인트 추가 |
| `GlobalExceptionHandlerTest` | 업무 오류가 `ErrorCode`의 상태(404)·`code`·`message`로, `data`는 `null`로 응답하는지 확인. 응답에 경로의 계좌번호가 없는지도 확인 |
| `GlobalExceptionHandlerTest` | `BusinessException(ErrorCode.INTERNAL_ERROR)`는 `IllegalArgumentException`으로 거부되는지 확인 |

## 검증

- 재현: 테스트를 먼저 쓰자 `BusinessException`이 없어 컴파일 실패. 예외 클래스만 만들고 처리기 없이 돌리자 404 대신 500(`expected: 404 but was: 500`)
- 5xx 방어: 테스트를 먼저 쓰자 예외가 나지 않아 실패, 생성자 검사를 넣은 뒤 통과
- 수정 후: `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 115개 통과(실패·에러 0)

### 서브 에이전트 검증

| 구분 | 지적 | 처리 |
|---|---|---|
| must-fix | 없음 | — |
| should | 생성자가 아무 `ErrorCode`나 받아 5xx도 업무 오류로 던질 수 있다. 그러면 ERROR 로그·`traceId`를 건너뛴다 | 4xx가 아니면 `IllegalArgumentException`. 테스트로 먼저 재현 |
| should | "ERROR 로그·Sentry로 보내지 않는다"가 두 파일에 반복되고, Sentry는 아직 없다 | `BusinessException` 주석에서 빼고, 로그 레벨 설명은 처리기에만 둠 |
| should | 업무 오류 테스트에 계좌번호 미노출 확인이 없다 | `doesNotContain(ACCOUNT_NUMBER)` 추가 |
| nit | "입력값을 넣으면 로그에 남는다" 주석이 지금 코드와 맞지 않는다(메시지는 고정 문구이고 로그에 찍지 않음) | 지움 |
| nit | 테스트가 Spring 404용 `NOT_FOUND`를 업무 오류로 쓴다 | ①-c2에서 `ACCOUNT_NOT_FOUND`가 생기면 바꿈 |
| nit | 로그 레벨이 INFO인지는 테스트하지 않는다 | 그대로 둠. 상태 404로 `handleUnexpected`(ERROR)를 타지 않았음이 드러난다 |
| 참고 | `BusinessException`이 다른 예외에 감싸져 올라오면 바깥 예외 기준으로 500이 될 수 있다 | 지금은 그런 경로가 없음. 확인 안 함 |

## 바뀐 파일

- `src/main/java/com/pocketbank/shared/BusinessException.java` (새 파일)
- `src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java`
- `src/test/java/com/pocketbank/shared/GlobalExceptionHandlerTest.java`
- `ROADMAP.md`, `docs/changes/04-withdrawal.md`

## 남은 작업

- ①-c2: `ErrorCode.ACCOUNT_NOT_FOUND`(404) 추가, `AccountService.deposit`이 없는 계좌에 `BusinessException`을 던짐. `AccountServiceTest`·`AccountControllerTest`의 "없는 계좌" 기대를 400 → 404로
- ①-d: 엔티티의 입력 거부를 업무 오류로 바꾸고, `AccountController`의 임시 `IllegalArgumentException` 처리기를 지운다

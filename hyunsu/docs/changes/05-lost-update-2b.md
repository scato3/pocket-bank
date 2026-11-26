# 레슨 5 · ②-b 락 대기 초과는 409 CONCURRENT_TRANSACTION

- 범위: 락 대기 상한(②-a)을 넘겨 나는 `PessimisticLockingFailureException`을 전역 처리기가 409 `CONCURRENT_TRANSACTION`으로 응답한다. 로그는 WARN
- 상태: 커밋 전
- 코드 파일 4개: 운영 `ErrorCode`·`GlobalExceptionHandler`, 테스트 `GlobalExceptionHandlerTest`·`AccountConcurrencyTest`(기대 예외를 `CannotAcquireLockException`으로 좁힌 한 줄. 처리기 주석이 이 테스트를 근거로 든다)
- 이름 결정: 코드 이름은 `CONCURRENT_TRANSACTION`(내부 용어 "lock"을 응답 계약에 드러내지 않는다), 상태는 규칙 `lock-timeout`을 따라 409

```json
// 전: HTTP 500, ERROR 로그
{ "code": "INTERNAL_ERROR", "message": "일시적인 오류가 발생했습니다", "data": { "traceId": "..." } }
// 후: HTTP 409, WARN 로그
{ "code": "CONCURRENT_TRANSACTION", "message": "처리 중인 다른 거래가 있습니다. 잠시 후 다시 시도해 주세요", "data": null }
```

---

## 운영 코드

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java b/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
--- a/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
@@ -13,6 +13,9 @@ public enum ErrorCode {
     // 아래 둘은 금액 자체는 맞지만 지금 계좌 상태로는 처리할 수 없다. 형식 오류(400)와 나눠 422 로 둔다
     BALANCE_LIMIT_EXCEEDED(HttpStatus.UNPROCESSABLE_CONTENT, "잔액 한도를 넘어 입금할 수 없습니다"),
     INSUFFICIENT_BALANCE(HttpStatus.UNPROCESSABLE_CONTENT, "잔액이 부족합니다"),
+    // 같은 계좌의 다른 거래와 겹쳐 처리하지 못했다. 요청 하나가 트랜잭션 하나라 롤백이 보장돼 다시 보내도 된다
+    // 여러 트랜잭션으로 나뉘는 흐름(지급 보류 → 송금 등)에서는 앞 단계가 커밋됐을 수 있어 이 코드로 재시도를 안내하지 않는다
+    CONCURRENT_TRANSACTION(HttpStatus.CONFLICT, "처리 중인 다른 거래가 있습니다. 잠시 후 다시 시도해 주세요"),
     INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "일시적인 오류가 발생했습니다");
 
     private final HttpStatus status;
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java b/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
--- a/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
@@ -1,9 +1,11 @@
 package com.pocketbank.shared;
 
+import java.sql.SQLException;
 import java.util.Map;
 import java.util.UUID;
 import org.slf4j.Logger;
 import org.slf4j.LoggerFactory;
+import org.springframework.dao.PessimisticLockingFailureException;
 import org.springframework.http.HttpHeaders;
 import org.springframework.http.HttpStatusCode;
 import org.springframework.http.MediaType;
@@ -26,6 +28,17 @@ class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
         return json(e.errorCode().status(), new HttpHeaders(), ApiResponse.failure(e.errorCode()));
     }
 
+    // 락 대기 상한(lock_timeout, 55P03)을 넘기면 CannotAcquireLockException 이 온다(AccountConcurrencyTest 가 확인)
+    // 데드락(40P01)도 소스상 같은 예외로 온다(실행 확인은 레슨 6). 클래스 이름이 같아 SQLState 로 둘을 구분한다
+    // 서버 버그가 아니라 혼잡이라 ERROR 대신 WARN 이다. 예외 메시지에는 SQL 이 있어 응답·로그에 싣지 않는다
+    @ExceptionHandler(PessimisticLockingFailureException.class)
+    ResponseEntity<Object> handleLockConflict(PessimisticLockingFailureException e) {
+        String sqlState = e.getMostSpecificCause() instanceof SQLException sql ? sql.getSQLState() : null;
+        log.warn("lock conflict: {} sqlState={}", e.getClass().getSimpleName(), sqlState);
+        ErrorCode code = ErrorCode.CONCURRENT_TRANSACTION;
+        return json(code.status(), new HttpHeaders(), ApiResponse.failure(code));
+    }
+
     // 처리기가 없으면 예외가 서블릿 밖으로 나가 Spring Boot 기본 오류 응답이 된다
     @ExceptionHandler(Exception.class)
     ResponseEntity<Object> handleUnexpected(Exception e) {
```

- `ErrorCode.CONCURRENT_TRANSACTION`(409): 다시 보내도 되는 조건(요청 하나 = 트랜잭션 하나라 롤백 보장)과, 여러 트랜잭션으로 나뉘는 흐름에서는 쓰지 않는다는 점을 주석에 적었다
- `handleLockConflict`: `PessimisticLockingFailureException`(하위에 `CannotAcquireLockException`)을 받는다. 서버 버그가 아니라 혼잡이라 ERROR가 아닌 WARN, 예외 메시지(SQL)는 응답·로그에 싣지 않는다. 락 대기 초과(55P03)와 데드락(40P01)이 같은 예외 클래스라 SQLState를 로그에 함께 남긴다(데드락 경로는 Spring·Hibernate 소스 기준, 실행 확인은 레슨 6)

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `AccountConcurrencyTest` | 락 대기 초과의 기대 예외를 `PessimisticLockingFailureException`에서 `CannotAcquireLockException`으로 좁힘 |
| `GlobalExceptionHandlerTest` | 테스트 컨트롤러가 `CannotAcquireLockException`(메시지에 SQL·계좌번호)을 던지면 409, `CONCURRENT_TRANSACTION`, 고정 문구, `data` null(`traceId` 없음), 응답에 SQL·계좌번호 없음 |

## 검증

- 재현: 처리기 없이 테스트를 먼저 쓰자 1개 실패(`expected: 409 but was: 500`)
- 수정 후: `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 145개 통과(실패·에러 0). 서브 에이전트 반영 뒤 다시 실행해도 같다

### 서브 에이전트 검증

| 구분 | 지적 | 처리 |
|---|---|---|
| must-fix | 없음. 처리기 우선순위(가장 가까운 예외 계층), 재시도 안전성(요청 하나 = 트랜잭션 하나, 롤백 뒤 처리기 도착), 409 선택, 로그·응답 민감정보 모두 문제없음 | — |
| should | 락 대기 초과와 데드락이 모두 `CannotAcquireLockException`이라 로그로 구분할 수 없다(Spring 7.0.10·Hibernate 7.4.13 소스) | SQLState를 로그에 함께 남김 |
| should | `ErrorCode` 주석 "롤백됐으니 다시 보내면 된다"는 요청 하나가 트랜잭션 하나일 때만 맞다 | 조건과 쓰지 않을 흐름을 주석에 |
| nit | 처리기 주석의 "확인: CannotAcquireLockException" 근거가 테스트에 없다(부모 타입만 확인) | 동시성 테스트의 기대 예외를 좁힘 |
| nit | 주석이 같은 결정(ERROR 아님/WARN)을 두 번 말한다 | 한 줄로 |
| nit | `Retry-After` 헤더 | 그대로. 선택 사항 |
| nit | 낙관적 락 실패(`ObjectOptimisticLockingFailureException`)는 다른 계열이라 500이 된다 | ③에서 다룬다(남은 작업) |
| 참고 | HTTP E2E(실제 락 → 409)는 필요 없다. 서비스 실제 DB 테스트(예외 종류·롤백)와 WebMvc 테스트(예외 → 409)가 나눠 덮고 사이의 정문·컨트롤러는 예외를 감싸지 않는다 | 그대로 |

## 바뀐 파일

- `src/main/java/com/pocketbank/shared/ErrorCode.java`
- `src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java`
- `src/test/java/com/pocketbank/shared/GlobalExceptionHandlerTest.java`
- `ROADMAP.md`, `docs/changes/05-lost-update.md`, 이 문서

## 남은 작업

- ③ 낙관적 락(`@Version`)과 비교. 낙관적 락 실패는 이 처리기에 걸리지 않아 지금은 500이다
- 클라이언트 HTTP 타임아웃이 락 대기 3초보다 짧으면 409를 받기 전에 끊기고 서버는 그 뒤 성공할 수 있다. 다시 보내면 두 번 처리된다(레슨 9 멱등키)
- 레슨 6: 데드락이 이 처리기로 오는지 확인, 레슨 9: 응답을 못 받은 요청의 안전한 재시도(멱등키)

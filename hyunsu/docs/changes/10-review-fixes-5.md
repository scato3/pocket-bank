# 레슨 10 · 레슨 11 전 보완 ②-b 유휴·풀 대기 상한, 라이브러리 내부에 기댄 분기 제거

- 범위:
  - 설정: 트랜잭션을 연 채 문장을 보내지 않는 세션은 DB가 끊는다. 풀이 바닥나면 30초가 아니라 3초만 기다린다
  - 제거: ②-a의 Hibernate 메시지 비교 분기를 지운다. 풀 고갈과 Hibernate flush 마감 초과는 500 + Sentry로 둔다
- 상태: 커밋 전
- 사용자 결정:
  - 작게 하고 끝낸다
  - 외부 비판("오류 처리가 라이브러리 내부 구현에 묶여 있다")을 받아들여 덜어내기 묶음부터 한다. 이 묶음이 그 첫 번째다
- 파일:
  - 운영 2개: `application.yml`, `GlobalExceptionHandler`
  - 테스트 2개: `DbTimeoutTest`, `GlobalExceptionHandlerTest`

---

## 판단: 무엇을 503으로 남기나

- **남긴다:** Spring이 **타입으로** 알려 주는 시간 초과만 503 `SERVICE_BUSY`로 답한다(`QueryTimeoutException`, `TransactionTimedOutException`). 처리기 하나로 끝나고 라이브러리 내부에 기대지 않는다.
- **지운다:**
  - Hibernate flush 마감 초과: 전용 타입이 없어 예외 문구("timeout expired")로 가려내야 했다.
  - 풀 고갈: Hikari 내부 구현(DB가 죽었을 때 원인을 붙이는지)으로 가려내야 했다. 이 판별은 작업 트리에만 있었고 커밋되지 않았다.
  - 둘 다 드문 경로이고 500 + Sentry로 두면 장애가 가려질 일도 없다.
- **경과:** 처음에는 서브 에이전트가 빈틈을 찾을 때마다 분기를 하나씩 더했다. 문구 비교와 cause 판별이 그렇게 생겼고, 외부 비판이 이 패턴을 짚었다.

## 파일별 변경

### `application.yml`

```diff
diff --git a/hyunsu/src/main/resources/application.yml b/hyunsu/src/main/resources/application.yml
index 5f48be5..6eb0923 100644
--- a/hyunsu/src/main/resources/application.yml
+++ b/hyunsu/src/main/resources/application.yml
@@ -18,12 +18,19 @@ spring:
       # SET 이 되돌아간다(확인: SHOW lock_timeout 이 0)
       # statement_timeout: 락이 아닌 이유(느린 디스크·인덱스)로 문장 하나가 멈추면 lock_timeout 이 걸리지 않아, 그 거래가 계좌 락과
       # 커넥션을 끝없이 쥔다. 락 대기도 문장 시간에 들어가 lock_timeout 보다 길게 둔다. 짧으면 락 대기가 409 대신 문장 초과로 끝난다
+      # idle_in_transaction_session_timeout: 트랜잭션을 연 채 문장을 보내지 않으면 트랜잭션 상한도 끊지 못한다(다음 문장에서만 잰다).
+      # 넘기면 DB 가 세션을 끊어 락을 푼다. 트랜잭션 상한(default-timeout)보다 짧으면 상한 안의 정상 거래도 끊겨 그 이상으로 둔다
       data-source-properties:
-        options: "-c lock_timeout=3s -c statement_timeout=5s"
+        options: "-c lock_timeout=3s -c statement_timeout=5s -c idle_in_transaction_session_timeout=10s"
+      # 풀이 바닥났을 때 커넥션을 기다리는 상한(ms). 기본 30초면 요청이 30초를 묶여 있다가 실패한다
+      connection-timeout: 3000
+      # 빌려줄 커넥션이 살아 있는지 확인하는 상한(ms). 기본 5초가 위 상한보다 길면 네트워크가 반쯤 끊겼을 때 대기가 8초까지 는다
+      # (HikariCP 7.0.2 는 이 순서를 검사하지 않는다)
+      validation-timeout: 1000
 
   transaction:
     # 문장마다 상한 안이어도 문장이 여럿이면 트랜잭션이 길어진다. 마감까지 남은 시간을 다음 문장의 실행 상한으로 건다(DbTimeoutTest)
-    # 문장을 보내지 않는 동안(자바 코드에서 멈춤)은 끊지 못한다
+    # 문장을 보내지 않는 동안(자바 코드에서 멈춤)은 끊지 못한다. 그 빈자리는 위 idle_in_transaction_session_timeout
     default-timeout: 10s
 
   flyway:
```

- 유휴 상한 10초 = 트랜잭션 상한 10초다.
  - 유휴가 10초 이어졌다면 마감도 이미 지났으니 정상 거래를 잘못 끊지 않는다.
  - 풀에서 쉬는 커넥션은 트랜잭션 밖이라 끊기지 않는다.
- `validation-timeout`은 Hikari 문서 권장대로 `connection-timeout`보다 짧게 둔다.

### `GlobalExceptionHandler`

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java b/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
index 2cb062f..964816c 100644
--- a/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
@@ -7,7 +7,6 @@ import java.util.List;
 import java.util.Map;
 import java.util.Objects;
 import java.util.UUID;
-import org.hibernate.TransactionException;
 import org.slf4j.Logger;
 import org.slf4j.LoggerFactory;
 import org.slf4j.MDC;
@@ -18,7 +17,6 @@ import org.springframework.http.HttpHeaders;
 import org.springframework.http.HttpStatusCode;
 import org.springframework.http.MediaType;
 import org.springframework.http.ResponseEntity;
-import org.springframework.orm.jpa.JpaSystemException;
 import org.springframework.transaction.TransactionTimedOutException;
 import org.springframework.validation.FieldError;
 import org.springframework.validation.ObjectError;
@@ -60,11 +58,11 @@ class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
         return json(code.status(), ApiResponse.failure(code));
     }
 
-    // DB 시간 초과는 세 모양으로 온다(DbTimeoutTest 가 확인). 처리기가 없으면 500 으로 Sentry 에 간다
+    // Spring 이 타입으로 알려 주는 DB 시간 초과만 503 으로 답한다(DbTimeoutTest 가 확인)
     //   문장 상한(statement_timeout)이나 마감까지 남은 시간으로 끊긴 문장: QueryTimeoutException(57014)
     //   마감이 지난 뒤 Spring 이 거는 문장(JdbcClient, 저장소 쿼리): TransactionTimedOutException
-    //   마감이 지난 뒤 Hibernate 가 직접 보내는 문장(커밋 flush 등): 아래 handleJpaSystem
-    // 한 번은 혼잡이라 WARN 이다. 계속 나면 DB 장애인데, 지금은 이 로그 말고 알림이 없다
+    // 마감이 지난 뒤 Hibernate 가 직접 보내는 문장(커밋 flush)과 커넥션 풀 대기 초과는 전용 타입이 없어 500 + Sentry 로 둔다.
+    // 라이브러리의 예외 문구나 내부 구현으로 가려내지 않는다
     @ExceptionHandler({QueryTimeoutException.class, TransactionTimedOutException.class})
     ResponseEntity<Object> handleDbTimeout(Exception e) {
         log.warn("db timeout: {}", e.getClass().getSimpleName());
@@ -72,18 +70,6 @@ class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
         return json(code.status(), ApiResponse.failure(code));
     }
 
-    // Hibernate 는 마감 초과에 전용 예외가 없어 범용 TransactionException 에 메시지로만 알린다(커밋 실패 등도 같은 타입이다)
-    // 그래서 메시지까지 본다. Hibernate 를 올려 문구가 바뀌면 DbTimeoutTest 가 실패한다
-    @ExceptionHandler(JpaSystemException.class)
-    ResponseEntity<Object> handleJpaSystem(JpaSystemException e) {
-        if (e.getCause() instanceof TransactionException cause
-                && cause.getMessage() != null
-                && cause.getMessage().contains("timeout expired")) {
-            return handleDbTimeout(e);
-        }
-        return handleUnexpected(e);
-    }
-
     // 처리기가 없으면 예외가 서블릿 밖으로 나가 Spring Boot 기본 오류 응답이 된다
     @ExceptionHandler(Exception.class)
     ResponseEntity<Object> handleUnexpected(Exception e) {
```

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `DbTimeoutTest` | 유휴 상한(`SHOW` → `10s`)을 본다. 풀의 커넥션을 모두 쥔 채 입금하면 2.5~8초 안에 실패한다(원인 `SQLTransientConnectionException`). 커밋 전 마감 초과 테스트는 Hibernate 예외 문구 단언을 빼고 롤백만 본다 |
| `GlobalExceptionHandlerTest` | Hibernate 마감 초과 503과 "다른 Hibernate 오류는 500" 테스트를 지웠다 |

## 검증

- **재현(설정):** 수정 전에 각 테스트가 실패하는 것을 확인했다.
  - 풀 고갈 테스트는 30.02초를 기다린 뒤 실패했다.
  - `SHOW idle_in_transaction_session_timeout`은 `0`이었다.
  - 수정 후 풀 고갈은 3.07초에 끝난다.
- **`./gradlew check`:** 종료 코드 0. `test` 494개 통과
- **서브 에이전트 검증**(풀 판별이 있던 버전 기준):

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음 | — |
| SHOULD IMPROVE | 원인 체인 검사가 DB 다운까지 503으로 덮는다 | 처음에는 `cause == null` 판별을 더했다. 외부 비판을 받고 풀 판별 자체를 지웠다(모두 500 + Sentry) |
| SHOULD IMPROVE | `validation-timeout`(5초)이 `connection-timeout`(3초)보다 길다 | 1초로 줄였다 |
| SHOULD IMPROVE | 유휴 상한은 트랜잭션 상한 이상이어야 한다는 조건이 주석에 없다 | yml 주석에 적었다 |
| ALTERNATIVE | PostgreSQL 17+ `transaction_timeout`, 풀 고갈은 Hikari 메트릭으로 알림 | 확인 안 함. 관측성 레슨 |
| DEFER | 트랜잭션이 여럿인 흐름이 생기면 "503이면 다시 보내도 된다"가 틀린다 | 그 흐름을 만들 때 |

## 바뀐 파일

```
 M ROADMAP.md
 M src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
 M src/main/resources/application.yml
 M src/test/java/com/pocketbank/account/domain/DbTimeoutTest.java
 M src/test/java/com/pocketbank/shared/GlobalExceptionHandlerTest.java
?? docs/changes/10-review-fixes-5.md
```

## 남은 작업 (덜어내기, 묶음별)

1. 멱등 예전 형식 제거: `readLegacy`, `result` 컬럼, 세 상태 CHECK, 컬럼 단위 GRANT(V15)
2. Tomcat 밸브 세 파일 제거(`JsonErrorReportValve`, `TomcatErrorPageConfig`, `CoyoteTestSupport`)
3. `RejectReason`·`ValidationCode` 단순화
4. `SentryEventScrubber`의 설정 실수 방어, `CursorProperties`의 `Arrays.fill`, `CursorCodec` 정규형 검사, 예금주 이름 검증 줄이기
5. 그다음 기존 ③ 동시성 테스트, ④ 이력 주석

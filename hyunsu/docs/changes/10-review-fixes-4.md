# 레슨 10 · 레슨 11 전 보완 ②-a 문장·트랜잭션 타임아웃

- 범위: 락이 아닌 이유로 DB가 멈출 때 거래가 계좌 락과 커넥션을 끝없이 쥐지 않게 한다. 문장 상한(`statement_timeout`)과 트랜잭션 상한(`spring.transaction.default-timeout`)을 걸고, 시간 초과를 503 `SERVICE_BUSY`로 답한다
- 상태: 커밋 전
- 사용자 결정:
  - 상한은 `lock_timeout`과 같은 접속 파라미터에 건다(DB 역할 `ALTER ROLE`이 아니라)
  - 시간 초과는 새 코드 503으로 답하고 Sentry로 보내지 않는다
  - ②를 둘로 나눈다. ②-b는 `idle_in_transaction_session_timeout`과 Hikari `connection-timeout`(풀 고갈 응답)
  - Hibernate가 마감 초과를 범용 예외로 알리는 경우(아래)는 예외 타입과 메시지를 함께 보고 503으로 보낸다
- 파일:
  - 운영 3개: `application.yml`, `ErrorCode`, `GlobalExceptionHandler`
  - 테스트 2개: `DbTimeoutTest`(새 파일), `GlobalExceptionHandlerTest`
  - 코드 파일이 4개로 묶음 상한(2~3개)을 하나 넘는다. 503 처리기를 HTTP 수준에서 확인하려면 처리기 테스트를 함께 고쳐야 해서다

---

## 막으려는 장애 흐름

1. 이체가 계좌를 잠근 뒤 원장 INSERT를 보냈는데, 느린 디스크나 인덱스 때문에 그 문장이 멈춘다. 락을 기다리는 게 아니라 `lock_timeout`이 걸리지 않는다
2. 그동안 계좌는 잠긴 채로 있다. 같은 계좌의 다른 요청은 3초 뒤 409를 받는다
3. 멈춘 요청은 끝없이 커넥션을 쥔다. 이런 요청이 풀 크기(10개)만큼 쌓이면 모든 요청이 커넥션을 기다린다(이 부분은 ②-b)

## 세 가지 시간 초과 경로 (실행으로 확인)

| 경우 | 예외 | 응답 |
|---|---|---|
| 문장이 5초를 넘김(서버 `statement_timeout`) | `QueryTimeoutException`, 원인 메시지 "statement timeout" | 503 |
| 트랜잭션 마감까지 남은 시간을 JDBC 실행 상한으로 걸었는데 넘김 | `QueryTimeoutException`, 원인 메시지 "user request" | 503 |
| 마감이 이미 지난 뒤 Spring이 거는 문장(JdbcClient, 저장소 쿼리) | `TransactionTimedOutException` | 503 |
| 마감이 이미 지난 뒤 Hibernate가 직접 보내는 문장(커밋 flush 등) | `JpaSystemException` ← `org.hibernate.TransactionException: Transaction timeout expired` | 503(메시지로 구분) |

- 넷째 경로는 서브 에이전트가 소스로 찾았고 재현해 확인했다. 처리기가 없을 때는 500으로 Sentry에 갔다. 롤백은 정상이었다(잔액 그대로).
- Hibernate는 이 경우에 전용 예외 타입이 없다. 커밋 실패 같은 다른 트랜잭션 오류도 같은 타입이라, 메시지에 "timeout expired"가 있을 때만 503으로 보낸다. 나머지는 지금처럼 500으로 처리한다. Hibernate를 올려 문구가 바뀌면 `DbTimeoutTest`가 실패해 알려 준다.
- 모든 돈 거래는 멱등키 선점부터 결과 저장까지 한 트랜잭션이다. 그래서 시간 초과가 나면 멱등 기록까지 함께 롤백되고, 같은 키로 다시 보내도 안전하다.

## 파일별 변경

### `application.yml`

- `statement_timeout=5s`: 락 대기도 문장 시간에 들어간다. 그래서 `lock_timeout`(3초)보다 길게 둬야 락 대기가 지금처럼 409로 끝난다. Flyway는 소유자 계정으로 따로 접속해 이 파라미터를 받지 않는다(서브 에이전트가 `DataSourceBuilder.derivedFrom` 소스로 확인).
- `default-timeout: 10s`: 문장마다 상한 안이어도 문장이 여럿이면 트랜잭션이 길어진다. Spring과 Hibernate가 마감까지 남은 시간을 다음 문장의 실행 상한으로 건다. 문장을 보내지 않는 동안(자바 코드가 멈춤)은 끊지 못한다. 그 빈자리는 ②-b의 `idle_in_transaction_session_timeout`이 막는다.

```diff
diff --git a/hyunsu/src/main/resources/application.yml b/hyunsu/src/main/resources/application.yml
index 21aca78..5f48be5 100644
--- a/hyunsu/src/main/resources/application.yml
+++ b/hyunsu/src/main/resources/application.yml
@@ -16,8 +16,15 @@ spring:
       # 커넥션을 만들 때 접속 파라미터로 건다. connection-init-sql 은 쓰지 않는다. Hikari 는 isolate-internal-queries 가
       # 꺼져 있으면 init SQL 을 커밋하지 않아(HikariCP 7.0.2 PoolBase.executeSql), auto-commit: false 에서는 롤백 때
       # SET 이 되돌아간다(확인: SHOW lock_timeout 이 0)
+      # statement_timeout: 락이 아닌 이유(느린 디스크·인덱스)로 문장 하나가 멈추면 lock_timeout 이 걸리지 않아, 그 거래가 계좌 락과
+      # 커넥션을 끝없이 쥔다. 락 대기도 문장 시간에 들어가 lock_timeout 보다 길게 둔다. 짧으면 락 대기가 409 대신 문장 초과로 끝난다
       data-source-properties:
-        options: "-c lock_timeout=3s"
+        options: "-c lock_timeout=3s -c statement_timeout=5s"
+
+  transaction:
+    # 문장마다 상한 안이어도 문장이 여럿이면 트랜잭션이 길어진다. 마감까지 남은 시간을 다음 문장의 실행 상한으로 건다(DbTimeoutTest)
+    # 문장을 보내지 않는 동안(자바 코드에서 멈춤)은 끊지 못한다
+    default-timeout: 10s
 
   flyway:
     # url 을 비우면 위 datasource url 에 이 계정으로 따로 접속한다. 앱 커넥션 풀은 쓰지 않는다
```

### `ErrorCode`

409(`CONCURRENT_TRANSACTION`)는 "다른 거래와 겹쳤다"는 뜻이라 원인이 다르다. 새 503 코드로 나눴다.

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java b/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
index 600c704..980bdcb 100644
--- a/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
@@ -40,6 +40,9 @@ public enum ErrorCode {
     // 같은 계좌의 다른 거래와 겹쳐 처리하지 못했다. 요청 하나가 트랜잭션 하나라 롤백이 보장돼 다시 보내도 된다
     // 여러 트랜잭션으로 나뉘는 흐름(지급 보류 → 송금 등)에서는 앞 단계가 커밋됐을 수 있어 이 코드로 재시도를 안내하지 않는다
     CONCURRENT_TRANSACTION(HttpStatus.CONFLICT, "처리 중인 다른 거래가 있습니다. 잠시 후 다시 시도해 주세요"),
+    // DB 가 정해 둔 시간 안에 답하지 못했다(문장·트랜잭션 상한). 다른 거래와 겹친 게 아니라 409 와 나눈다
+    // 트랜잭션 하나가 통째로 롤백돼 다시 보내도 된다. 이유는 CONCURRENT_TRANSACTION 과 같다
+    SERVICE_BUSY(HttpStatus.SERVICE_UNAVAILABLE, "지금은 처리할 수 없습니다. 잠시 후 다시 시도해 주세요"),
     INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "일시적인 오류가 발생했습니다");
 
     private final HttpStatus status;
```

### `GlobalExceptionHandler`

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java b/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
index d93c8cd..2cb062f 100644
--- a/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
@@ -7,15 +7,19 @@ import java.util.List;
 import java.util.Map;
 import java.util.Objects;
 import java.util.UUID;
+import org.hibernate.TransactionException;
 import org.slf4j.Logger;
 import org.slf4j.LoggerFactory;
 import org.slf4j.MDC;
 import org.springframework.context.MessageSourceResolvable;
 import org.springframework.dao.PessimisticLockingFailureException;
+import org.springframework.dao.QueryTimeoutException;
 import org.springframework.http.HttpHeaders;
 import org.springframework.http.HttpStatusCode;
 import org.springframework.http.MediaType;
 import org.springframework.http.ResponseEntity;
+import org.springframework.orm.jpa.JpaSystemException;
+import org.springframework.transaction.TransactionTimedOutException;
 import org.springframework.validation.FieldError;
 import org.springframework.validation.ObjectError;
 import org.springframework.validation.method.ParameterValidationResult;
@@ -56,6 +60,30 @@ class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
         return json(code.status(), ApiResponse.failure(code));
     }
 
+    // DB 시간 초과는 세 모양으로 온다(DbTimeoutTest 가 확인). 처리기가 없으면 500 으로 Sentry 에 간다
+    //   문장 상한(statement_timeout)이나 마감까지 남은 시간으로 끊긴 문장: QueryTimeoutException(57014)
+    //   마감이 지난 뒤 Spring 이 거는 문장(JdbcClient, 저장소 쿼리): TransactionTimedOutException
+    //   마감이 지난 뒤 Hibernate 가 직접 보내는 문장(커밋 flush 등): 아래 handleJpaSystem
+    // 한 번은 혼잡이라 WARN 이다. 계속 나면 DB 장애인데, 지금은 이 로그 말고 알림이 없다
+    @ExceptionHandler({QueryTimeoutException.class, TransactionTimedOutException.class})
+    ResponseEntity<Object> handleDbTimeout(Exception e) {
+        log.warn("db timeout: {}", e.getClass().getSimpleName());
+        ErrorCode code = ErrorCode.SERVICE_BUSY;
+        return json(code.status(), ApiResponse.failure(code));
+    }
+
+    // Hibernate 는 마감 초과에 전용 예외가 없어 범용 TransactionException 에 메시지로만 알린다(커밋 실패 등도 같은 타입이다)
+    // 그래서 메시지까지 본다. Hibernate 를 올려 문구가 바뀌면 DbTimeoutTest 가 실패한다
+    @ExceptionHandler(JpaSystemException.class)
+    ResponseEntity<Object> handleJpaSystem(JpaSystemException e) {
+        if (e.getCause() instanceof TransactionException cause
+                && cause.getMessage() != null
+                && cause.getMessage().contains("timeout expired")) {
+            return handleDbTimeout(e);
+        }
+        return handleUnexpected(e);
+    }
+
     // 처리기가 없으면 예외가 서블릿 밖으로 나가 Spring Boot 기본 오류 응답이 된다
     @ExceptionHandler(Exception.class)
     ResponseEntity<Object> handleUnexpected(Exception e) {
```

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `DbTimeoutTest`(새 파일) | 풀 커넥션의 `SHOW statement_timeout`이 `5s`이고 트랜잭션 기본 상한이 10초인지 본다. 테스트에서만 원장 줄 INSERT를 느리게 하는 트리거(금액 7777만)를 소유자 접속으로 걸고 끝나면 지운다. 이 트리거로 세 경우를 확인한다. 문장 상한은 4.5~7.5초 안에서 "statement timeout"으로 끊긴다. 트랜잭션 2초 상한은 "user request"로 끊긴다. 커밋 전 마감이 지나면 Hibernate가 막는다. 세 경우 모두 잔액, 원장, 멱등 기록이 롤백된다 |
| `GlobalExceptionHandlerTest` | 세 모양의 시간 초과가 모두 503 `SERVICE_BUSY`이고, SQL과 계좌번호가 응답에 없으며, Sentry로 가지 않는다. 시간 초과가 아닌 Hibernate 트랜잭션 오류는 500이다 |

## 검증

- **재현:** 설정을 넣기 전에 `DbTimeoutTest`를 돌렸다.
  - 문장 상한 테스트는 원장 줄 두 개가 각각 8초씩, 16초 내내 걸리고 예외가 나지 않아 실패했다.
  - `SHOW statement_timeout`은 `0`, 기본 상한은 `-1`로 실패했다.
  - 설정을 넣은 뒤 통과했다.
- **변이 확인:** 아래 둘을 각각 빼면 HTTP 테스트가 503 대신 500으로 실패했다. 확인 후 되돌렸다.
  - `QueryTimeoutException`·`TransactionTimedOutException` 처리기
  - `JpaSystemException` 처리기
- **기존 테스트:** 락 대기 테스트(`AccountConcurrencyTest`)는 여전히 3초에 `CannotAcquireLockException`(409)으로 끝난다.
- **`./gradlew check`:** 종료 코드 0. `test` 493개 통과. 실행 전에 다른 Gradle 실행이 없는 것을 확인했다.
- **서브 에이전트 검증:**

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 처리기 주석이 "마감이 지난 뒤 문장은 `TransactionTimedOutException`"이라고 했지만, Hibernate가 직접 보내는 문장은 `JpaSystemException`이 된다 | 재현으로 확인했다. 처리기를 추가하고(사용자 결정: 타입과 메시지) 주석을 세 경로로 고쳤다 |
| SHOULD IMPROVE | "로그 빈도로 알아챈다"는 주석이 없는 운영 장치를 전제한다 | "지금은 이 로그 말고 알림이 없다"로 고쳤다 |
| SHOULD IMPROVE | "롤백돼 다시 보내도 된다"는 설명이 세 곳에 있다 | `ErrorCode` 한 곳에만 남겼다 |
| SHOULD IMPROVE | 테스트가 어느 타임아웃이 끊었는지 시간 범위로만 구분한다 | 원인 메시지("statement timeout", "user request")로 단언한다 |
| ALTERNATIVE | 503에 `Retry-After` 헤더 | 클라이언트 재시도 정책을 정할 때 검토한다 |
| ALTERNATIVE | 이체는 락을 여러 번 기다려 대기 합계가 10초에 닿으면 마지막 대기가 409 대신 503이 된다 | 둘 다 롤백이라 재시도 안전성은 같다. 응답 코드만 다르다 |
| ALTERNATIVE | Hibernate는 남은 시간을 초 단위로 내림하고 최소 1초를 건다 | 테스트 주석에 반영했다 |
| DEFER | 대사(`LedgerReconciliation`) 전체 스캔이 5초·10초 상한에 걸린다. `@Transactional(timeout)`만으로는 서버 `statement_timeout`이 먼저 끊는다 | 대사 배치를 만들 때 `SET LOCAL statement_timeout`이나 배치용 커넥션 |
| DEFER | 시간 초과 빈도 메트릭과 알림 | 관측성 레슨 |
| DEFER | Hikari `connection-timeout`(기본 30초)이 트랜잭션 상한보다 길고, 풀이 고갈되면 500 + Sentry | ②-b |
| KEEP | `statement_timeout` > `lock_timeout`. readOnly 트랜잭션에도 기본 상한이 걸린다. Flyway에는 영향이 없다. 57014는 JDBC와 Hibernate 두 경로 모두 `QueryTimeoutException`이다. 지금 코드에서는 롤백되니 재시도해도 안전하다 | — |

- 확인 안 함: COMMIT 자체가 서버 `statement_timeout`에 걸렸을 때의 결과(PostgreSQL 소스), 동기 복제 대기 중 취소.

## 바뀐 파일

```
 M ROADMAP.md
 M src/main/java/com/pocketbank/shared/ErrorCode.java
 M src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
 M src/main/resources/application.yml
 M src/test/java/com/pocketbank/shared/GlobalExceptionHandlerTest.java
?? docs/changes/10-review-fixes-4.md
?? src/test/java/com/pocketbank/account/domain/DbTimeoutTest.java
```

## 남은 작업

- ②-b `idle_in_transaction_session_timeout`, Hikari `connection-timeout`, 풀 고갈 응답
- ③ 동시성 테스트 개선, ④ 이력 주석 정리

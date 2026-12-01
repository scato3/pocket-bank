# 레슨 10 · ④-c ErrorReporter

- 범위: Sentry로 보내는 책임을 `ErrorReporter`로 뺀다. 추적 ID를 인자로 받아 태그로 붙이고, 어디서 보냈는지 `report_source` 태그를 단다. 보고가 실패해도 오류 응답은 그대로 나간다
- 상태: 커밋 전. ④-a·④-b도 아직 커밋 전이다
- 사용자 지정(커밋 전 검토 6, 7, 9, 11번):
  - 레슨 11의 대사 장애 전송을 고려해 책임을 분리한다.
  - MDC가 비어 처리기가 새 추적 ID를 만든 경우에도 응답과 태그가 일치해야 한다.
  - 호출이나 전송이 실패해도 HTTP 응답에 영향이 없어야 한다.
  - 전송 실패 테스트를 추가한다.
- 파일:
  - 운영 3개: `ErrorReporter`(새 파일), `GlobalExceptionHandler`, `application.yml`
  - 테스트 4개: `ErrorReporterTest`(새 파일), `GlobalExceptionHandlerTest`, `SentryReportingTest`, `AccountControllerErrorTest`
  - 2~3개를 넘는 이유: 처리기가 `ErrorReporter` 빈을 받게 되어, 처리기를 띄우는 슬라이스 테스트 두 곳에 `@Import` 한 줄씩이 필요하다

---

## 바뀐 흐름

```
전: unexpected() ─ log.error ─ Sentry.captureException(e)      // 태그는 MDC 에서(context-tags)
후: unexpected() ─ log.error ─ errorReporter.reportHttpUnexpected(e, traceId)
                                 └ scopes.captureException(e, scope → traceId, report_source=http_unexpected)
```

- **추적 ID를 인자로 받는 이유:** 처리기는 MDC에 추적 ID가 없으면(필터를 거치지 않은 호출) 새 UUID를 만들어 응답에 싣는다. 이때 태그를 MDC에서 다시 읽으면 값이 비어 응답과 어긋난다. 응답에 실은 값을 그대로 넘긴다. 그래서 yml의 `context-tags: traceId`는 지웠다.
- **`report_source`:** `http_unexpected`. 레슨 11에서는 대사 이상을 다른 출처로 보낸다. 다음 묶음(④-d)에서 이 태그가 없는 이벤트, 즉 SDK가 스스로 모은 이벤트를 버린다(사용자 결정).
- **실패 격리:**
  - SDK는 `captureException` 안의 예외를 이미 삼킨다(확인: `Scopes.captureExceptionInternal`이 `catch (Throwable)`). 그래도 SDK 밖의 실패, 예를 들어 우리가 넘기는 콜백의 실패까지 막으려고 `RuntimeException`을 잡아 WARN으로 남긴다. 로그에는 추적 ID와 예외 클래스 이름만 남긴다.
  - `Error`(메모리 부족 등)는 잡지 않는다.

## 설계 비교

| 결정 | 채택 | 대안 | 이유 |
|---|---|---|---|
| Sentry 접근 | 생성자 두 개: 공개 기본 생성자는 `ScopesAdapter.getInstance()`, 패키지 생성자는 테스트용 `IScopes` | `ObjectProvider<IScopes>` 하나로 받기 | Sentry 자동 설정의 `IScopes` 빈도 같은 `ScopesAdapter`다(확인: `SentryAutoConfiguration.sentryHub`). 기본 생성자라 Sentry 자동 설정이 없는 `@WebMvcTest`에서도 만들 수 있다. Spring은 `@Autowired`가 없으면 인자 없는 생성자를 고른다 |
| 메서드 | 의도별 공개 메서드(`reportHttpUnexpected`) + private `capture(Source, …)` | `reportUnexpected(Throwable, traceId)` 하나 | 처음에는 이름이 `reportUnexpected`인데 출처가 HTTP로 고정돼 있었다. 레슨 11의 배치 오류가 이 메서드를 부르면 `http_unexpected`로 잘못 분류된다(서브 에이전트 지적) |
| 출처 | `Source` enum | 문자열 상수 | ④-d의 허용 목록이 이 enum을 그대로 쓴다 |

## diff

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java b/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
index 7484a6e..d93c8cd 100644
--- a/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
@@ -31,6 +31,12 @@ class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
 
     private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);
 
+    private final ErrorReporter errorReporter;
+
+    GlobalExceptionHandler(ErrorReporter errorReporter) {
+        this.errorReporter = errorReporter;
+    }
+
     // 예상한 실패라 INFO 로만 남긴다. ERROR 로 남기면 잔액 부족 같은 정상 거절이 장애 알림을 뒤덮는다
     // 없으면 아래 Exception 처리기로 떨어져 500 이 된다(테스트로 확인)
     @ExceptionHandler(BusinessException.class)
@@ -151,10 +157,12 @@ class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
     // 응답에는 고정 문구만 싣는다. 예외 메시지에 SQL·내부 값이 들어 있을 수 있다
     // traceId 는 보통 요청 필터(TraceIdFilter)가 만든 값이라 응답 헤더와 같다. MDC 에 없을 때만(필터를 거치지 않은 호출) 새로 만들고,
     // 그때는 헤더와 다르다
-    private static ResponseEntity<Object> unexpected(Exception e, HttpStatusCode statusCode, HttpHeaders headers) {
+    private ResponseEntity<Object> unexpected(Exception e, HttpStatusCode statusCode, HttpHeaders headers) {
         String traceId = Objects.requireNonNullElseGet(
                 MDC.get(TraceIdFilter.MDC_KEY), () -> UUID.randomUUID().toString());
         log.error("unexpected error traceId={}", traceId, e);
+        // 예상 못 한 오류만 여기까지 온다. 업무 오류·검증 오류·락 충돌은 위 처리기에서 끝나 보내지 않는다
+        errorReporter.reportHttpUnexpected(e, traceId);
         return json(statusCode, headers, ApiResponse.failure(ErrorCode.INTERNAL_ERROR, Map.of("traceId", traceId)));
     }
 
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/ErrorReporter.java b/hyunsu/src/main/java/com/pocketbank/shared/ErrorReporter.java
new file mode 100644
index 0000000..f531bc2
--- /dev/null
+++ b/hyunsu/src/main/java/com/pocketbank/shared/ErrorReporter.java
@@ -0,0 +1,63 @@
+package com.pocketbank.shared;
+
+import io.sentry.IScopes;
+import io.sentry.ScopesAdapter;
+import org.slf4j.Logger;
+import org.slf4j.LoggerFactory;
+import org.springframework.stereotype.Component;
+
+// 오류 추적 서비스(Sentry)로 보내는 길. 무엇을 보낼지는 이 클래스를 부르는 코드가 정하고, 보낸 곳을 report_source 태그로 남긴다
+@Component
+public class ErrorReporter {
+
+    private static final Logger log = LoggerFactory.getLogger(ErrorReporter.class);
+
+    static final String TRACE_ID_TAG = "traceId";
+    static final String SOURCE_TAG = "report_source";
+
+    enum Source {
+        HTTP_UNEXPECTED("http_unexpected");
+
+        private final String tag;
+
+        Source(String tag) {
+            this.tag = tag;
+        }
+
+        String tag() {
+            return tag;
+        }
+    }
+
+    private final IScopes scopes;
+
+    // Sentry 자동 설정이 만드는 IScopes 빈도 같은 ScopesAdapter 다(확인: sentry-spring-boot-4 SentryAutoConfiguration).
+    // 직접 쓰면 Sentry 자동 설정이 없는 슬라이스 테스트(@WebMvcTest)에서도 빈을 만들 수 있다
+    public ErrorReporter() {
+        this(ScopesAdapter.getInstance());
+    }
+
+    ErrorReporter(IScopes scopes) {
+        this.scopes = scopes;
+    }
+
+    // traceId 는 응답에 실은 값을 그대로 받는다. MDC 에서 다시 읽으면 필터를 거치지 않은 호출에서 응답과 태그가 어긋난다
+    public void reportHttpUnexpected(Throwable error, String traceId) {
+        capture(Source.HTTP_UNEXPECTED, error, traceId);
+    }
+
+    private void capture(Source source, Throwable error, String traceId) {
+        // SDK 는 captureException 안의 예외를 삼키지만(확인: Scopes.captureExceptionInternal) 그 밖의 실패도 호출한 쪽을 막지 않게 한다
+        try {
+            scopes.captureException(error, scope -> {
+                scope.setTag(TRACE_ID_TAG, traceId);
+                scope.setTag(SOURCE_TAG, source.tag());
+            });
+        } catch (RuntimeException e) {
+            log.warn(
+                    "failed to report error traceId={} cause={}",
+                    traceId,
+                    e.getClass().getSimpleName());
+        }
+    }
+}
```

`application.yml`: `context-tags: traceId`를 지웠고, 첫 줄 주석은 "오류는 ErrorReporter가 보낸다"로 고쳤다.

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `ErrorReporterTest`(새 파일) | 가짜 `IScopes`로 확인한다. 넘긴 추적 ID와 `report_source=http_unexpected`만 태그로 붙고, `captureException`이 예외를 던져도 호출한 쪽에 예외가 나가지 않는다. 전역 SDK를 쓰지 않아 기본 `test` 작업에서 돈다 |
| `GlobalExceptionHandlerTest` | MDC를 비우고 처리기를 직접 부른다. 응답의 `data.traceId`와 보고에 넘긴 추적 ID가 같은지 본다. 슬라이스에 `ErrorReporter`를 `@Import`한다 |
| `SentryReportingTest` | 이벤트 태그 `report_source=http_unexpected`를 확인한다. 전송기가 예외를 던져도 응답이 500 `INTERNAL_ERROR`이고 `X-Trace-Id`와 `data.traceId`가 있는지 본다. 이 경우 예외는 SDK가 먼저 삼키고, `ErrorReporter`의 catch는 `ErrorReporterTest`가 맡는다 |
| `AccountControllerErrorTest` | 슬라이스에 `ErrorReporter`를 `@Import`한다 |

## 검증

- **재현 → 수정:** 테스트를 먼저 바꾸자 `ErrorReporter`가 없어 컴파일에 실패했다. 구현하자 통과했다. MDC 대체값 테스트는 처리기가 추적 ID를 인자로 넘기기 때문에 통과한다. 예전처럼 태그를 MDC에서 읽으면 비교할 값 자체가 없다.
- **`./gradlew check`:** 종료 코드 0. `test` 464개, `sentryTest` 5개 통과
- **다른 Gradle 실행:** 실행 전에 `ps`로 확인했다. 떠 있던 것은 사용자의 `bootRun`(19:47 시작) 하나뿐이었다.

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | `ErrorReporter` 주석이 아직 없는 동작("`report_source`가 없는 이벤트는 보내지 않는다")을 사실처럼 적었다 | 지웠다. ④-d에서 구현할 때 다시 쓴다 |
| SHOULD IMPROVE | 메서드 이름과 고정된 출처가 맞지 않는다 | `reportHttpUnexpected` + `capture(Source, …)` |
| SHOULD IMPROVE | "DSN이 없으면 아무것도 하지 않는다"가 yml과 겹친다 | `ErrorReporter`에서 지웠다 |
| ALTERNATIVE | `ObjectProvider<IScopes>` 생성자 하나 / 태그 이름 표기 통일(`traceId`는 camelCase, `report_source`는 snake_case) | 지금 방식도 흔한 관용구다. `traceId`는 응답 헤더·로그와 같은 이름이라 그대로 둔다 |
| DEFER | 레슨 11 `reportAnomaly`: message 문구에 계좌번호를 넣지 않는다. 배치에는 추적 ID 필터가 없으니 대사 실행 ID 같은 상관 ID를 받는다 | 레슨 11 |
| DEFER | 서블릿 필터 단계의 예외는 처리기에 오지 않아 보고되지 않는다(확인 안 함) / `sentry-logback`을 넣으면 두 번 보낸다 / `sentry.debug=true`면 SDK 로그에 예외 메시지가 남는다 | 그때 |
| KEEP | `RuntimeException`만 잡기, 추적 ID를 한 번 정해 응답과 보고에 같이 쓰기, 요청 스레드에서 동기로 보내기(scrubber가 `RequestContextHolder`를 쓴다) | — |

## 바뀐 파일

```
 M .env.example
 M ROADMAP.md
 M build.gradle.kts
 M docs/changes/10-validation-errors.md
 M src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
 M src/main/resources/application.yml
 M src/test/java/com/pocketbank/channel/api/AccountControllerErrorTest.java
 M src/test/java/com/pocketbank/shared/GlobalExceptionHandlerTest.java
?? docs/changes/10-validation-errors-7.md
?? docs/changes/10-validation-errors-8.md
?? src/main/java/com/pocketbank/shared/ErrorReporter.java
?? src/main/java/com/pocketbank/shared/SentryEventScrubber.java
?? src/test/java/com/pocketbank/shared/ErrorReporterTest.java
?? src/test/java/com/pocketbank/shared/SentryDisabledTest.java
?? src/test/java/com/pocketbank/shared/SentryReportingTest.java
```

## 남은 작업

④-d 정제 정책 강화. 그다음 단독 clean check

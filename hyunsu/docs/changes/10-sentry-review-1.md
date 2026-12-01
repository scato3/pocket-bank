# 레슨 10 · Sentry 과잉 방어 축소 A (운영 코드와 그 테스트)

- 범위: Sentry 정제 코드를 "실제로 실린 누출"을 막는 만큼만 남긴다. 운영 코드와 그 테스트를 함께 줄여 이 묶음만으로 `check`가 통과한다
- 근거: 사용자 검토 문서 `docs/changes/10-sentry-review.md`(기준 커밋 `c05dfb7`). 판단 기준은 "지금 코드에 그 값을 채우거나 그 경로를 부르는 곳이 있는가"
- 상태: 커밋 전. ①-a(거래번호, `10-review-fixes-1.md`)도 작업 트리에 함께 있다(사용자 결정: 나중에 함께 푸시)
- 사용자 결정:
  - 검토 문서의 1~19번은 제거한다.
  - 다만 10번(트랜잭션 차단)은 남긴다. 환경변수 하나로 트랜잭션이 전체 URL을 싣고 나간 것이 재현됐기 때문이다.
  - 11번(Breadcrumb 차단)도 남긴다. 같은 날, 같은 조건에서 재현됐다(`10-validation-errors-7.md` 재현 3). 검토 문서는 이것을 "10번과 같은 가정"으로 분류했지만, 둘 다 실제로 실렸다.
  - 묶음마다 `check`가 통과하도록 나눈다. A는 운영 코드와 그 테스트, B는 빌드 격리를 되돌린다.
- 파일:
  - 운영 4개: `SentryEventScrubber`, `ErrorReporter`, `SentryConfig`(삭제), `application.yml`
  - 테스트 3개: `SentryReportingTest`, `ErrorReporterTest`, `SentryEventScrubberTest`(삭제)

---

## 남긴 것과 지운 것

| 남김 | 근거(재현) |
|---|---|
| 요청을 메서드 + 경로 패턴으로 새로 만들기, 트랜잭션 이름을 패턴으로 | URL 경로의 계좌번호·쿼리·헤더가 실렸다 |
| 예외 메시지 지우기(원인 체인 포함) | SQL 오류의 `Key (account_number)=(...)`가 실렸다 |
| Breadcrumb 지우기 + yml `max-breadcrumbs: 0` | 환경변수로 켜자 요청 URI가 실렸다 |
| 트랜잭션 보내지 않기 | 환경변수로 추적을 켜자 트랜잭션 3건이 전체 URL·헤더를 싣고 나갔다 |
| 요청 밖 이벤트는 request·transaction 지우기 | 죽은 스레드 예외 통합을 다시 켜서 이 경로가 실제로 쓰인다 |
| `traceId` 태그, 5xx만 보내기, 빈 DSN이면 꺼짐, 테스트 작업의 `SENTRY_DSN=""` | 검토 문서의 "같이 남길 것" |

| 지움 | 이유(검토 문서 번호) |
|---|---|
| `report_source` 태그, 출처 없는 이벤트 폐기(1), 죽은 스레드 예외 통합 끄기(2) | 보내는 곳이 한 곳이고, 다른 경로로 온 이벤트도 같은 정제를 거친다. 죽은 스레드 예외는 정제된 채로 받는 편이 운영에 낫다 |
| 태그·문맥 허용 목록(3), trace 문맥 다시 만들기(4), 자유 칸 지우기(5), `send-modules: false`(6), mechanism·프레임 칸(7), 첨부(8), 로그·메트릭 콜백(9) | 그 값을 채우거나 그 경로를 부르는 코드가 없다 |
| 정제·전송 실패 try/catch(12, 13) | SDK가 이미 버리거나 삼킨다(확인: `SentryClient.executeBeforeSend`, `Scopes.captureExceptionInternal`) |
| `SentryConfig`(14) | 클라이언트가 보낸 `baggage` 값은 보낸 사람 자신의 값이라 고객 정보 유출이 아니다. 대가였던 "모든 이벤트의 Sentry trace_id가 같음"도 사라진다. 서버가 만드는 봉투 헤더에는 URL로 지은 트랜잭션 이름이 실리지 않는다(`Baggage.isHighQualityTransactionName`, 서브 에이전트 확인) |

크기: `SentryEventScrubber` 161 → 57줄, `ErrorReporter` 73 → 30줄, `SentryReportingTest` 307 → 약 240줄. `SentryEventScrubberTest`(175줄)와 `SentryConfig`(24줄)는 삭제했다.

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/ErrorReporter.java b/hyunsu/src/main/java/com/pocketbank/shared/ErrorReporter.java
index d962baf..82ca852 100644
--- a/hyunsu/src/main/java/com/pocketbank/shared/ErrorReporter.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/ErrorReporter.java
@@ -2,41 +2,13 @@ package com.pocketbank.shared;
 
 import io.sentry.IScopes;
 import io.sentry.ScopesAdapter;
-import org.slf4j.Logger;
-import org.slf4j.LoggerFactory;
 import org.springframework.stereotype.Component;
 
-// 오류 추적 서비스(Sentry)로 보내는 단 하나의 길. 무엇을 보낼지는 이 클래스를 부르는 코드가 정하고, 보낸 곳을 report_source 태그로 남긴다
+// 오류 추적 서비스(Sentry)로 보내는 창구. 무엇을 보낼지는 이 클래스를 부르는 코드가 정한다
 @Component
 public class ErrorReporter {
 
-    private static final Logger log = LoggerFactory.getLogger(ErrorReporter.class);
-
     static final String TRACE_ID_TAG = "traceId";
-    static final String SOURCE_TAG = "report_source";
-
-    enum Source {
-        HTTP_UNEXPECTED("http_unexpected");
-
-        private final String tag;
-
-        Source(String tag) {
-            this.tag = tag;
-        }
-
-        String tag() {
-            return tag;
-        }
-    }
-
-    static boolean isKnownSource(String tag) {
-        for (Source source : Source.values()) {
-            if (source.tag.equals(tag)) {
-                return true;
-            }
-        }
-        return false;
-    }
 
     private final IScopes scopes;
 
@@ -51,22 +23,8 @@ public class ErrorReporter {
     }
 
     // traceId 는 응답에 실은 값을 그대로 받는다. MDC 에서 다시 읽으면 필터를 거치지 않은 호출에서 응답과 태그가 어긋난다
+    // 보내다 실패해도 SDK 가 예외를 삼켜 오류 응답은 그대로 나간다(확인: Scopes.captureExceptionInternal)
     public void reportHttpUnexpected(Throwable error, String traceId) {
-        capture(Source.HTTP_UNEXPECTED, error, traceId);
-    }
-
-    private void capture(Source source, Throwable error, String traceId) {
-        // SDK 는 captureException 안의 예외를 삼키지만(확인: Scopes.captureExceptionInternal) 그 밖의 실패도 호출한 쪽을 막지 않게 한다
-        try {
-            scopes.captureException(error, scope -> {
-                scope.setTag(TRACE_ID_TAG, traceId);
-                scope.setTag(SOURCE_TAG, source.tag());
-            });
-        } catch (RuntimeException e) {
-            log.warn(
-                    "failed to report error traceId={} cause={}",
-                    traceId,
-                    e.getClass().getSimpleName());
-        }
+        scopes.captureException(error, scope -> scope.setTag(TRACE_ID_TAG, traceId));
     }
 }
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/SentryConfig.java b/hyunsu/src/main/java/com/pocketbank/shared/SentryConfig.java
deleted file mode 100644
index 9e215d4..0000000
--- a/hyunsu/src/main/java/com/pocketbank/shared/SentryConfig.java
+++ /dev/null
@@ -1,24 +0,0 @@
-package com.pocketbank.shared;
-
-import jakarta.servlet.Filter;
-import org.springframework.boot.web.servlet.FilterRegistrationBean;
-import org.springframework.context.annotation.Bean;
-import org.springframework.context.annotation.Configuration;
-
-@Configuration(proxyBeanMethods = false)
-class SentryConfig {
-
-    // Sentry 자동 설정의 SentryTracingFilter 는 추적이 꺼져 있어도 클라이언트의 sentry-trace·baggage 헤더를 이어받는다.
-    // 그 값(sentry-user_id 등 아무 값)이 봉투 헤더에 실리는데, 봉투 헤더는 beforeSend 를 지나지 않아 정제할 수 없다
-    // (확인: SentryTracingFilter.doFilterInternal, SentryClient.getTraceContext, SentryReportingTest)
-    // 자동 설정은 이 이름의 빈이 없을 때만 필터를 만든다(@ConditionalOnMissingBean(name = "sentryTracingFilter")). 같은 이름으로 막고 끈다
-    // 대가: 요청마다 새 Sentry trace 를 시작하던 곳도 이 필터라, 모든 이벤트의 Sentry trace_id 가 프로세스 동안 같다(확인: Scope 복사 생성자).
-    // 요청과 이벤트는 Sentry trace_id 가 아니라 traceId 태그(응답 X-Trace-Id·로그와 같은 값)로 잇는다
-    @Bean
-    FilterRegistrationBean<Filter> sentryTracingFilter() {
-        FilterRegistrationBean<Filter> registration =
-                new FilterRegistrationBean<>((request, response, chain) -> chain.doFilter(request, response));
-        registration.setEnabled(false);
-        return registration;
-    }
-}
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/SentryEventScrubber.java b/hyunsu/src/main/java/com/pocketbank/shared/SentryEventScrubber.java
index 9e4648c..be6cc37 100644
--- a/hyunsu/src/main/java/com/pocketbank/shared/SentryEventScrubber.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/SentryEventScrubber.java
@@ -2,146 +2,34 @@ package com.pocketbank.shared;
 
 import io.sentry.Hint;
 import io.sentry.SentryEvent;
-import io.sentry.SentryLogEvent;
-import io.sentry.SentryMetricsEvent;
 import io.sentry.SentryOptions;
-import io.sentry.SpanContext;
-import io.sentry.protocol.Mechanism;
 import io.sentry.protocol.Request;
-import io.sentry.protocol.SentryException;
-import io.sentry.protocol.SentryStackFrame;
 import io.sentry.protocol.SentryTransaction;
 import jakarta.servlet.http.HttpServletRequest;
-import java.util.Collections;
-import java.util.HashMap;
-import java.util.Map;
-import java.util.Set;
-import org.slf4j.Logger;
-import org.slf4j.LoggerFactory;
 import org.springframework.stereotype.Component;
 import org.springframework.web.context.request.RequestContextHolder;
 import org.springframework.web.context.request.ServletRequestAttributes;
 import org.springframework.web.servlet.HandlerMapping;
 
-// Sentry 로 나가기 직전의 마지막 관문. ErrorReporter 가 보낸 것만 보내고, 그 안에서도 남길 값만 고른다
-// send-default-pii 를 꺼도 URL 전체(경로의 계좌번호)·쿼리·민감 목록 밖의 헤더·예외 메시지·Breadcrumb 의 URI 가 실리고,
-// 누가 scope 에 넣은 태그·extra·contexts 도 그대로 실린다(확인: SentryReportingTest)
-// yml 의 max-breadcrumbs: 0 과 추적 꺼짐은 환경변수(SENTRY_MAX_BREADCRUMBS, SENTRY_TRACES_SAMPLE_RATE)로 덮인다. 그래도 여기서 막는다
+// Sentry 로 나가기 직전의 정제. send-default-pii 를 꺼도 URL 전체(경로의 계좌번호)·쿼리·민감 목록 밖의 헤더·
+// 예외 메시지가 실리고, 환경변수로 Breadcrumb·추적을 켜면 요청 URI 가 실린다(재현: docs/changes/10-validation-errors-7.md)
+// 실제로 실린 것만 막는다(검토: docs/changes/10-sentry-review.md)
 @Component
-class SentryEventScrubber
-        implements SentryOptions.BeforeSendCallback,
-                SentryOptions.BeforeSendTransactionCallback,
-                SentryOptions.Logs.BeforeSendLogCallback,
-                SentryOptions.Metrics.BeforeSendMetricCallback {
-
-    private static final Logger log = LoggerFactory.getLogger(SentryEventScrubber.class);
-
-    private static final Set<String> ALLOWED_TAGS = Set.of(ErrorReporter.TRACE_ID_TAG, ErrorReporter.SOURCE_TAG);
-    // runtime 은 자바 버전. trace 는 아래에서 ID·op 만 남겨 다시 만든다
-    private static final Set<String> ALLOWED_CONTEXTS = Set.of("runtime", "trace");
+class SentryEventScrubber implements SentryOptions.BeforeSendCallback, SentryOptions.BeforeSendTransactionCallback {
 
     @Override
     public SentryEvent execute(SentryEvent event, Hint hint) {
-        // 출처가 없는 이벤트는 SDK 가 스스로 모은 것이다(자동 수집기, 다른 라이브러리의 captureException)
-        if (!ErrorReporter.isKnownSource(event.getTag(ErrorReporter.SOURCE_TAG))) {
-            return null;
-        }
-        // 정제하다 실패하면 원본을 보내지 않는다. 예외를 던져도 SDK 가 버리지만(확인: SentryClient.executeBeforeSend) 기대지 않는다
-        try {
-            scrub(event);
-            // 첨부는 beforeSend 뒤에 봉투에 실려 따로 거를 곳이 없다(확인: SentryClient.captureEvent)
-            hint.clearAttachments();
-            return event;
-        } catch (RuntimeException e) {
-            log.warn(
-                    "dropped Sentry event: scrubbing failed cause={}",
-                    e.getClass().getSimpleName());
-            return null;
-        }
-    }
-
-    // 성능 추적(트랜잭션)은 보내지 않는다. 트랜잭션은 beforeSend 를 지나지 않고 전체 URL·헤더를 싣는다
-    @Override
-    public SentryTransaction execute(SentryTransaction transaction, Hint hint) {
-        return null;
-    }
-
-    // 로그·메트릭도 보내지 않는다. Sentry.logger()·Sentry.metrics() 를 직접 부르면 기본 설정에서도 나간다
-    // (확인: LoggerApi.captureLog 는 SDK 가 켜졌는지만 본다, SentryOptions.Metrics 기본 켜짐)
-    @Override
-    public SentryLogEvent execute(SentryLogEvent event) {
-        return null;
-    }
-
-    @Override
-    public SentryMetricsEvent execute(SentryMetricsEvent metric, Hint hint) {
-        return null;
-    }
-
-    private static void scrub(SentryEvent event) {
-        Map<String, String> tags = new HashMap<>(event.getTags() == null ? Map.of() : event.getTags());
-        tags.keySet().retainAll(ALLOWED_TAGS);
-        event.setTags(tags);
-        for (String key : Collections.list(event.getContexts().keys())) {
-            if (!ALLOWED_CONTEXTS.contains(key)) {
-                event.getContexts().remove(key);
-            }
-        }
-        // 추적이 켜지면 span 의 description(외부 호출의 전체 URL)·data·tags 가 이 문맥에 실린다(확인: SpanContext 직렬화)
-        SpanContext trace = event.getContexts().getTrace();
-        if (trace != null) {
-            event.getContexts()
-                    .setTrace(new SpanContext(
-                            trace.getTraceId(),
-                            trace.getSpanId(),
-                            trace.getOperation(),
-                            trace.getParentSpanId(),
-                            null));
-        }
-        // 직접 쓰는 문구·임의 값을 담는 칸. ErrorReporter 는 쓰지 않는다
-        event.setMessage(null);
-        event.setExtras(null);
-        event.setFingerprints(null);
-        event.setLogger(null);
-        event.setModules(null);
-        event.setThreads(null);
-        event.setDebugMeta(null);
-        event.setBreadcrumbs(null);
-        event.setUser(null);
+        // 예외 종류와 스택만 남긴다. 메시지는 SQL 오류의 "Key (account_number)=(...)"처럼 입력값을 담는다. 전체 내용은 traceId 로 로그에서 본다
         if (event.getExceptions() != null) {
-            event.getExceptions().forEach(SentryEventScrubber::scrubException);
-        }
-        scrubRequest(event);
-    }
-
-    // 예외 종류·스택 위치(함수·줄 번호)만 남긴다. 메시지는 SQL 오류의 "Key (account_number)=(...)"처럼 입력값을 담는다
-    // 전체 내용은 traceId 로 로그에서 본다. 프레임의 지역 변수·소스 줄은 지금 Java SDK 가 채우지 않는다(확인: 호출하는 곳 없음)
-    private static void scrubException(SentryException exception) {
-        exception.setValue(null);
-        Mechanism mechanism = exception.getMechanism();
-        if (mechanism != null) {
-            mechanism.setDescription(null);
-            mechanism.setHelpLink(null);
-            mechanism.setData(null);
-            mechanism.setMeta(null);
-        }
-        if (exception.getStacktrace() != null && exception.getStacktrace().getFrames() != null) {
-            for (SentryStackFrame frame : exception.getStacktrace().getFrames()) {
-                frame.setVars(null);
-                frame.setContextLine(null);
-                frame.setPreContext(null);
-                frame.setPostContext(null);
-            }
+            event.getExceptions().forEach(exception -> exception.setValue(null));
         }
-    }
-
-    private static void scrubRequest(SentryEvent event) {
+        // yml 의 max-breadcrumbs: 0 은 환경변수(SENTRY_MAX_BREADCRUMBS)로 덮인다. 켜지면 요청마다 URI 가 쌓인다
+        event.setBreadcrumbs(null);
         HttpServletRequest current = currentRequest();
         if (current == null) {
-            // 요청 밖에서 남은 요청 정보·트랜잭션 이름은 출처를 알 수 없다
             event.setRequest(null);
             event.setTransaction(null);
-            return;
+            return event;
         }
         // 경로 패턴(/api/accounts/{accountNumber}/deposits)만. 어느 API 인지는 알고 계좌번호는 남지 않는다
         String pattern = (String) current.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
@@ -151,6 +39,14 @@ class SentryEventScrubber
         event.setRequest(request);
         // 패턴이 없을 때 비우지 않으면 SDK 가 실제 URI(계좌번호)로 이름을 짓는다(확인: sentry-spring-7 SpringServletTransactionNameProvider)
         event.setTransaction(pattern == null ? null : current.getMethod() + " " + pattern);
+        return event;
+    }
+
+    // 성능 추적(트랜잭션)은 보내지 않는다. 트랜잭션은 beforeSend 를 지나지 않고 전체 URL·헤더를 싣는데,
+    // yml 에서 꺼 둔 추적도 환경변수(SENTRY_TRACES_SAMPLE_RATE) 하나로 켜진다
+    @Override
+    public SentryTransaction execute(SentryTransaction transaction, Hint hint) {
+        return null;
     }
 
     private static HttpServletRequest currentRequest() {
diff --git a/hyunsu/src/main/resources/application.yml b/hyunsu/src/main/resources/application.yml
index a72508e..21aca78 100644
--- a/hyunsu/src/main/resources/application.yml
+++ b/hyunsu/src/main/resources/application.yml
@@ -46,7 +46,8 @@ logging:
     # 로그 줄마다 요청의 추적 ID(TraceIdFilter)를 찍는다. Spring Boot 기본 로그 형식의 상관 ID 자리에 들어간다
     correlation: "[%X{traceId:-}] "
 
-# 오류는 ErrorReporter 가 보낸다. SDK 의 자동 수집기(SentryExceptionResolver, 순서 1)는 우리 처리기(순서 0)가 모든 예외를 먼저 받아 아무것도 못 받는다(확인: 소스)
+# HTTP 5xx 는 ErrorReporter 가, 요청 밖 스레드가 처리하지 못한 예외는 SDK 가 보낸다. 둘 다 SentryEventScrubber 를 거친다
+# SDK 의 자동 수집기(SentryExceptionResolver, 순서 1)는 우리 처리기(순서 0)가 모든 예외를 먼저 받아 아무것도 못 받는다(확인: 소스)
 sentry:
   # 비어 있으면 SDK 가 꺼져 아무것도 보내지 않는다(확인: sentry 8.64.0 Sentry.preInitConfigurations)
   dsn: ${SENTRY_DSN:}
@@ -54,11 +55,6 @@ sentry:
   # 이것만으로는 개인정보가 다 막히지 않는다. 나머지는 SentryEventScrubber
   send-default-pii: false
   max-breadcrumbs: 0
-  # 켜 두면 죽은 스레드의 예외로 SDK 가 출처 태그 없는 이벤트를 만들고 SentryEventScrubber 가 버린다. 만들지도 않게 끈다
-  # 배치·비동기가 생기면 그 코드가 ErrorReporter 를 부른다
-  enable-uncaught-exception-handler: false
-  # 의존성 목록(모듈 이름·버전). 쓰지 않는다
-  send-modules: false
 
 pocketbank:
   transfer:
```

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `SentryReportingTest` | 테스트 다섯 개로 줄였다. (1) 500이면 한 건이고 traceId 태그가 응답과 같다. (2) 이벤트 어디에도 입력값이 없고 요청은 메서드·패턴뿐, Breadcrumb 없음. (3) 요청 밖에서 보낸 이벤트도 입력값과 request가 없다. (4) 추적을 켜도 트랜잭션은 0건이다. (5) 4xx와 락 충돌은 0건이다(응답 code까지 확인). 추적과 Breadcrumb는 테스트 설정으로 켠다. 지운 것: scope 주입, 출처 없는 이벤트 폐기, baggage 헤더, 전송 실패 테스트 |
| `ErrorReporterTest` | traceId 태그 테스트 하나만 남겼다(출처 태그, 실패 삼키기 테스트는 지웠다) |
| `SentryEventScrubberTest` | 삭제. 남은 동작은 `SentryReportingTest`가 실제 이벤트 JSON으로 확인한다 |

## 검증

- **`./gradlew check`:** 종료 코드 0. `test` 465개, `sentryTest` 6개 통과. 실행 전에 다른 Gradle 실행이 없는 것을 확인했다
- **남긴 두 차단이 의미가 있는지:** 트랜잭션 콜백을 빼면 (4)가, Breadcrumb 줄을 빼면 (2)가 실패하고 되돌리면 통과했다(바꿔 넣어 보며 확인)
- **서브 에이전트 검증:**

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음. 재현된 누출은 모두 막힌다 | — |
| SHOULD IMPROVE | Breadcrumb도 재현된 누출인데 트랜잭션과 기준이 달랐다 | 사용자 결정으로 남겼다 |
| SHOULD IMPROVE | 죽은 스레드 예외를 다시 받게 되면서 요청 밖 이벤트 경로가 실제로 쓰이는데, 이를 확인하는 테스트가 없었다 | (3) 추가 |
| SHOULD IMPROVE | yml 주석 "오류는 ErrorReporter가 보낸다"가 반만 맞다 / 정제기 주석의 재현 근거가 테스트를 가리킨다 | 고쳤다 |
| SHOULD IMPROVE | ROADMAP·레슨 문서에 축소 사실이 없다 | 추가했다(이력은 지우지 않았다) |
| ALTERNATIVE | 클라이언트가 Sentry trace_id를 정할 수 있다(무결성 문제, 개인정보 아님). 우리 `traceId` 태그는 서버 값이라 추적 대응은 그대로다 | 레슨 24에서 다시 본다 |
| DEFER | 묶음 B에서 한 JVM으로 돌아가면 이 테스트의 컨텍스트가 전역 SDK를 켠 채 남는다. 죽은 스레드 예외 통합도 켜져 있어 다른 테스트의 스레드 예외가 가짜 전송기로 갈 수 있다(네트워크로는 안 나간다). `hasSize(1)`이 흔들리지 않는지 `clean check`를 두 번 이상 돌려 확인한다 | 묶음 B |
| KEEP | `ErrorReporter` 주석("SDK가 예외를 삼킨다"), MDC 대체값 테스트, `SentryDisabledTest`(묶음 B에서 삭제) | — |

검토 문서의 "남길 것" 표에는 재현 3(환경변수로 켰을 때의 트랜잭션·Breadcrumb)이 빠져 있다. 사용자 문서라 고치지 않고 이 보고서에 적는다.

## 바뀐 파일

```
 M ROADMAP.md
 M src/main/java/com/pocketbank/account/AccountApi.java
 M src/main/java/com/pocketbank/account/domain/AccountService.java
 M src/main/java/com/pocketbank/account/domain/IdempotencyStore.java
 M src/main/java/com/pocketbank/channel/api/AccountController.java
 M src/main/java/com/pocketbank/shared/ErrorReporter.java
 D src/main/java/com/pocketbank/shared/SentryConfig.java
 M src/main/java/com/pocketbank/shared/SentryEventScrubber.java
 M src/main/resources/application.yml
 M src/test/java/com/pocketbank/account/AccountApiTest.java
 M src/test/java/com/pocketbank/account/domain/AccountCancelTest.java
 M src/test/java/com/pocketbank/account/domain/AccountConcurrencyTest.java
 M src/test/java/com/pocketbank/account/domain/AccountIdempotencyTest.java
 M src/test/java/com/pocketbank/account/domain/AccountServiceTest.java
 M src/test/java/com/pocketbank/account/domain/IdempotencyStoreConcurrencyTest.java
 M src/test/java/com/pocketbank/account/domain/IdempotencyStoreTest.java
 M src/test/java/com/pocketbank/shared/ErrorReporterTest.java
 D src/test/java/com/pocketbank/shared/SentryEventScrubberTest.java
 M src/test/java/com/pocketbank/shared/SentryReportingTest.java
?? docs/changes/10-review-fixes-1.md
?? docs/changes/10-sentry-review.md
?? src/main/java/com/pocketbank/account/TransactionResult.java
```

## 남은 작업

묶음 B: `sentryTest` 작업·`forkEvery`·`@Tag("sentry")`·JaCoCo 병합 제거, `SentryDisabledTest` 삭제, `SENTRY_DSN=""`는 유지

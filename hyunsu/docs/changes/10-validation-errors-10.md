# 레슨 10 · ④-d Sentry 정제 정책 강화

- 범위: `ErrorReporter`가 보낸 이벤트만 보내고, 그 안에서도 남길 값을 고른다(허용 목록). 정제에 실패하면 이벤트를 버린다. 쓰지 않는 수집 경로(트랜잭션, 로그, 메트릭, 첨부, 죽은 스레드 예외, 클라이언트 추적 헤더 이어받기)는 끄거나 막는다
- 상태: 커밋 전
- 사용자 지정: 커밋 전 검토 12개 항목 중 1~5, 8, 10번
- 사용자 결정:
  - SDK가 스스로 모은 이벤트는 모두 버리고, 죽은 스레드 예외를 모으는 통합도 끈다.
  - 봉투 단계에서는 전송기를 감싸지 않는다. 설정으로 끄고 테스트로 지킨다.
- 파일:
  - 운영 4개: `SentryEventScrubber`, `SentryConfig`(새 파일), `ErrorReporter`, `application.yml`
  - 테스트 2개: `SentryEventScrubberTest`(새 파일), `SentryReportingTest`
  - 2~3개를 넘는 이유: 출처 확인(`ErrorReporter`), 정제(`SentryEventScrubber`), 수집 경로 끄기(설정, 필터 빈)가 함께 있어야 한 정책이 된다

---

## 재현 (테스트를 먼저 바꿈)

| 재현 | 결과 |
|---|---|
| 앱에서 scope에 태그·extra·contexts·fingerprint로 계좌번호를 넣고 500을 낸다 | 태그 `customer=100-24681357`이 그대로 나갔다 |
| 테스트에서 `Sentry.captureException`을 직접 부른다(출처 태그 없음) | 이벤트가 나갔다 |
| 단위: message·extra·문맥·태그·fingerprint·logger에 가짜 개인정보, 예외 mechanism·프레임의 자유 칸, 요청 문맥 없이 남은 요청·트랜잭션 이름, 정제 중 예외 | 5개 모두 실패(값이 남거나, 원본이 그대로 오거나, NPE가 밖으로 나감) |
| 클라이언트가 `sentry-trace`와 `baggage`(`sentry-public_key`, `sentry-user_id=…`, `sentry-transaction=계좌번호`)를 보낸다 | 그 값이 봉투 헤더 `trace`에 실렸다. `SentryConfig`를 빼면 실패하고 넣으면 통과한다(바꿔 넣어 보며 확인). 헤더는 `trace_id`와 `public_key`가 함께 있을 때만 실린다(`Baggage.toTraceContext`) |
| 죽은 스레드 예외 통합 | 설정을 빼면 `UncaughtExceptionHandlerIntegration`이 기본 처리기로 등록돼 실패한다(바꿔 넣어 보며 확인) |

## 정책

| 항목 | 처리 | 근거 |
|---|---|---|
| 출처(`report_source`) | `ErrorReporter.Source`에 없는 출처이거나 출처가 없으면 버린다 | 무엇을 보낼지는 우리 코드만 정한다(사용자 결정) |
| 태그 | `traceId`, `report_source`만 | scope에 누가 무엇을 넣든 나가지 않는다 |
| 문맥(contexts) | `runtime`(자바 버전)과 `trace`만. `trace`는 trace_id·span_id·parent_span_id·operation으로 다시 만든다 | 추적이 켜지면 span의 description(외부 호출의 전체 URL)·data·tags가 이 문맥에 실린다. `os`는 JVM에서 채우는 곳이 없어 뺐다(서브 에이전트 확인) |
| message, extra, fingerprint, logger, modules, threads, debug_meta, breadcrumbs, user | 지운다 | 자유 문구와 임의 값이 들어가는 칸이다. `ErrorReporter`는 쓰지 않는다 |
| 예외 | 종류, 모듈, 스택 위치(함수·파일·줄), mechanism 종류만 남긴다. 메시지, mechanism의 description·data·meta·help_link, 프레임의 vars·소스 줄은 지운다 | 프레임의 지역 변수와 소스 줄은 지금 SDK가 채우지 않는다(확인: 호출하는 곳 없음). 그래도 지운다 |
| 요청 | 요청 스레드면 메서드와 경로 패턴만. 요청 문맥이 없으면 request와 transaction 이름을 모두 지운다 | 요청 밖에서 남은 값은 출처를 알 수 없다 |
| 첨부 | `hint.clearAttachments()` | 첨부는 beforeSend 뒤에 봉투에 실린다(`SentryClient.captureEvent`) |
| 정제 실패 | 이벤트를 버리고 WARN 로그(예외 종류만) | 원본을 보내지 않는다. SDK도 콜백 예외 시 버리지만 거기에 기대지 않는다 |
| 트랜잭션, 로그, 메트릭 | 콜백에서 null을 돌려준다 | `Sentry.logger()`·`Sentry.metrics()`를 직접 부르면 기본 설정에서도 나간다(`LoggerApi.captureLog`, `SentryOptions.Metrics` 기본 켜짐) |
| 죽은 스레드 예외 | `enable-uncaught-exception-handler: false` | 출처 없는 이벤트를 아예 만들지 않는다 |
| 의존성 목록 | `send-modules: false` | 쓰지 않는다 |
| 클라이언트 추적 헤더 | 이름이 같은 `sentryTracingFilter` 빈을 꺼진 상태로 등록해 자동 설정의 필터를 대신한다 | 봉투 헤더는 beforeSend를 지나지 않아 정제할 수 없다. 자동 설정이 `@ConditionalOnMissingBean(name = "sentryTracingFilter")`라 대신할 수 있다 |
| 프로파일링 | 그대로 둔다 | 기본값이 null이라 꺼져 있다(`profilesSampleRate`, `profileSessionSampleRate`) |

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/ErrorReporter.java b/hyunsu/src/main/java/com/pocketbank/shared/ErrorReporter.java
index f531bc2..d962baf 100644
--- a/hyunsu/src/main/java/com/pocketbank/shared/ErrorReporter.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/ErrorReporter.java
@@ -6,7 +6,7 @@ import org.slf4j.Logger;
 import org.slf4j.LoggerFactory;
 import org.springframework.stereotype.Component;
 
-// 오류 추적 서비스(Sentry)로 보내는 길. 무엇을 보낼지는 이 클래스를 부르는 코드가 정하고, 보낸 곳을 report_source 태그로 남긴다
+// 오류 추적 서비스(Sentry)로 보내는 단 하나의 길. 무엇을 보낼지는 이 클래스를 부르는 코드가 정하고, 보낸 곳을 report_source 태그로 남긴다
 @Component
 public class ErrorReporter {
 
@@ -29,6 +29,15 @@ public class ErrorReporter {
         }
     }
 
+    static boolean isKnownSource(String tag) {
+        for (Source source : Source.values()) {
+            if (source.tag.equals(tag)) {
+                return true;
+            }
+        }
+        return false;
+    }
+
     private final IScopes scopes;
 
     // Sentry 자동 설정이 만드는 IScopes 빈도 같은 ScopesAdapter 다(확인: sentry-spring-boot-4 SentryAutoConfiguration).
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/SentryConfig.java b/hyunsu/src/main/java/com/pocketbank/shared/SentryConfig.java
new file mode 100644
index 0000000..9e215d4
--- /dev/null
+++ b/hyunsu/src/main/java/com/pocketbank/shared/SentryConfig.java
@@ -0,0 +1,24 @@
+package com.pocketbank.shared;
+
+import jakarta.servlet.Filter;
+import org.springframework.boot.web.servlet.FilterRegistrationBean;
+import org.springframework.context.annotation.Bean;
+import org.springframework.context.annotation.Configuration;
+
+@Configuration(proxyBeanMethods = false)
+class SentryConfig {
+
+    // Sentry 자동 설정의 SentryTracingFilter 는 추적이 꺼져 있어도 클라이언트의 sentry-trace·baggage 헤더를 이어받는다.
+    // 그 값(sentry-user_id 등 아무 값)이 봉투 헤더에 실리는데, 봉투 헤더는 beforeSend 를 지나지 않아 정제할 수 없다
+    // (확인: SentryTracingFilter.doFilterInternal, SentryClient.getTraceContext, SentryReportingTest)
+    // 자동 설정은 이 이름의 빈이 없을 때만 필터를 만든다(@ConditionalOnMissingBean(name = "sentryTracingFilter")). 같은 이름으로 막고 끈다
+    // 대가: 요청마다 새 Sentry trace 를 시작하던 곳도 이 필터라, 모든 이벤트의 Sentry trace_id 가 프로세스 동안 같다(확인: Scope 복사 생성자).
+    // 요청과 이벤트는 Sentry trace_id 가 아니라 traceId 태그(응답 X-Trace-Id·로그와 같은 값)로 잇는다
+    @Bean
+    FilterRegistrationBean<Filter> sentryTracingFilter() {
+        FilterRegistrationBean<Filter> registration =
+                new FilterRegistrationBean<>((request, response, chain) -> chain.doFilter(request, response));
+        registration.setEnabled(false);
+        return registration;
+    }
+}
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/SentryEventScrubber.java b/hyunsu/src/main/java/com/pocketbank/shared/SentryEventScrubber.java
index bafc155..9e4648c 100644
--- a/hyunsu/src/main/java/com/pocketbank/shared/SentryEventScrubber.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/SentryEventScrubber.java
@@ -2,52 +2,157 @@ package com.pocketbank.shared;
 
 import io.sentry.Hint;
 import io.sentry.SentryEvent;
+import io.sentry.SentryLogEvent;
+import io.sentry.SentryMetricsEvent;
 import io.sentry.SentryOptions;
+import io.sentry.SpanContext;
+import io.sentry.protocol.Mechanism;
 import io.sentry.protocol.Request;
+import io.sentry.protocol.SentryException;
+import io.sentry.protocol.SentryStackFrame;
 import io.sentry.protocol.SentryTransaction;
 import jakarta.servlet.http.HttpServletRequest;
+import java.util.Collections;
+import java.util.HashMap;
+import java.util.Map;
+import java.util.Set;
+import org.slf4j.Logger;
+import org.slf4j.LoggerFactory;
 import org.springframework.stereotype.Component;
 import org.springframework.web.context.request.RequestContextHolder;
 import org.springframework.web.context.request.ServletRequestAttributes;
 import org.springframework.web.servlet.HandlerMapping;
 
-// Sentry 로 나가기 직전의 마지막 관문. 처리기의 captureException 뿐 아니라 SDK 가 스스로 잡는 이벤트(죽은 스레드의 예외 등)도 지난다
-// send-default-pii 를 꺼도 URL 전체(경로의 계좌번호)·쿼리·민감 목록 밖의 헤더·예외 메시지·Breadcrumb 의 URI 가 실린다(확인: SentryReportingTest)
-// 요청 정보는 남길 것만 고른다(레슨 10 ④ 사용자 결정). message·extra·contexts·tags 는 그대로 지나가니, 직접 쓰는 문구에 입력값을 넣지 않는다
+// Sentry 로 나가기 직전의 마지막 관문. ErrorReporter 가 보낸 것만 보내고, 그 안에서도 남길 값만 고른다
+// send-default-pii 를 꺼도 URL 전체(경로의 계좌번호)·쿼리·민감 목록 밖의 헤더·예외 메시지·Breadcrumb 의 URI 가 실리고,
+// 누가 scope 에 넣은 태그·extra·contexts 도 그대로 실린다(확인: SentryReportingTest)
 // yml 의 max-breadcrumbs: 0 과 추적 꺼짐은 환경변수(SENTRY_MAX_BREADCRUMBS, SENTRY_TRACES_SAMPLE_RATE)로 덮인다. 그래도 여기서 막는다
 @Component
-class SentryEventScrubber implements SentryOptions.BeforeSendCallback, SentryOptions.BeforeSendTransactionCallback {
+class SentryEventScrubber
+        implements SentryOptions.BeforeSendCallback,
+                SentryOptions.BeforeSendTransactionCallback,
+                SentryOptions.Logs.BeforeSendLogCallback,
+                SentryOptions.Metrics.BeforeSendMetricCallback {
+
+    private static final Logger log = LoggerFactory.getLogger(SentryEventScrubber.class);
+
+    private static final Set<String> ALLOWED_TAGS = Set.of(ErrorReporter.TRACE_ID_TAG, ErrorReporter.SOURCE_TAG);
+    // runtime 은 자바 버전. trace 는 아래에서 ID·op 만 남겨 다시 만든다
+    private static final Set<String> ALLOWED_CONTEXTS = Set.of("runtime", "trace");
 
     @Override
     public SentryEvent execute(SentryEvent event, Hint hint) {
-        // 예외 종류와 스택만 남긴다. 메시지는 SQL 오류의 "Key (account_number)=(...)"처럼 입력값을 담는다. 전체 내용은 traceId 로 로그에서 본다
-        if (event.getExceptions() != null) {
-            event.getExceptions().forEach(exception -> exception.setValue(null));
+        // 출처가 없는 이벤트는 SDK 가 스스로 모은 것이다(자동 수집기, 다른 라이브러리의 captureException)
+        if (!ErrorReporter.isKnownSource(event.getTag(ErrorReporter.SOURCE_TAG))) {
+            return null;
         }
-        HttpServletRequest current = currentRequest();
-        if (current == null) {
-            event.setRequest(null);
-        } else {
-            // 경로 패턴(/api/accounts/{accountNumber}/deposits)만. 어느 API 인지는 알고 계좌번호는 남지 않는다
-            String pattern = (String) current.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
-            Request request = new Request();
-            request.setMethod(current.getMethod());
-            request.setUrl(pattern);
-            event.setRequest(request);
-            // 패턴이 없을 때 비우지 않으면 SDK 가 실제 URI(계좌번호)로 이름을 짓는다(확인: sentry-spring-7 SpringServletTransactionNameProvider)
-            event.setTransaction(pattern == null ? null : current.getMethod() + " " + pattern);
+        // 정제하다 실패하면 원본을 보내지 않는다. 예외를 던져도 SDK 가 버리지만(확인: SentryClient.executeBeforeSend) 기대지 않는다
+        try {
+            scrub(event);
+            // 첨부는 beforeSend 뒤에 봉투에 실려 따로 거를 곳이 없다(확인: SentryClient.captureEvent)
+            hint.clearAttachments();
+            return event;
+        } catch (RuntimeException e) {
+            log.warn(
+                    "dropped Sentry event: scrubbing failed cause={}",
+                    e.getClass().getSimpleName());
+            return null;
         }
-        event.setBreadcrumbs(null);
-        event.setUser(null);
-        return event;
     }
 
-    // 성능 추적(트랜잭션)은 보내지 않는다. 예상 못 한 오류만 보낸다(사용자 결정). 트랜잭션은 beforeSend 를 지나지 않고 전체 URL·헤더를 싣는다
+    // 성능 추적(트랜잭션)은 보내지 않는다. 트랜잭션은 beforeSend 를 지나지 않고 전체 URL·헤더를 싣는다
     @Override
     public SentryTransaction execute(SentryTransaction transaction, Hint hint) {
         return null;
     }
 
+    // 로그·메트릭도 보내지 않는다. Sentry.logger()·Sentry.metrics() 를 직접 부르면 기본 설정에서도 나간다
+    // (확인: LoggerApi.captureLog 는 SDK 가 켜졌는지만 본다, SentryOptions.Metrics 기본 켜짐)
+    @Override
+    public SentryLogEvent execute(SentryLogEvent event) {
+        return null;
+    }
+
+    @Override
+    public SentryMetricsEvent execute(SentryMetricsEvent metric, Hint hint) {
+        return null;
+    }
+
+    private static void scrub(SentryEvent event) {
+        Map<String, String> tags = new HashMap<>(event.getTags() == null ? Map.of() : event.getTags());
+        tags.keySet().retainAll(ALLOWED_TAGS);
+        event.setTags(tags);
+        for (String key : Collections.list(event.getContexts().keys())) {
+            if (!ALLOWED_CONTEXTS.contains(key)) {
+                event.getContexts().remove(key);
+            }
+        }
+        // 추적이 켜지면 span 의 description(외부 호출의 전체 URL)·data·tags 가 이 문맥에 실린다(확인: SpanContext 직렬화)
+        SpanContext trace = event.getContexts().getTrace();
+        if (trace != null) {
+            event.getContexts()
+                    .setTrace(new SpanContext(
+                            trace.getTraceId(),
+                            trace.getSpanId(),
+                            trace.getOperation(),
+                            trace.getParentSpanId(),
+                            null));
+        }
+        // 직접 쓰는 문구·임의 값을 담는 칸. ErrorReporter 는 쓰지 않는다
+        event.setMessage(null);
+        event.setExtras(null);
+        event.setFingerprints(null);
+        event.setLogger(null);
+        event.setModules(null);
+        event.setThreads(null);
+        event.setDebugMeta(null);
+        event.setBreadcrumbs(null);
+        event.setUser(null);
+        if (event.getExceptions() != null) {
+            event.getExceptions().forEach(SentryEventScrubber::scrubException);
+        }
+        scrubRequest(event);
+    }
+
+    // 예외 종류·스택 위치(함수·줄 번호)만 남긴다. 메시지는 SQL 오류의 "Key (account_number)=(...)"처럼 입력값을 담는다
+    // 전체 내용은 traceId 로 로그에서 본다. 프레임의 지역 변수·소스 줄은 지금 Java SDK 가 채우지 않는다(확인: 호출하는 곳 없음)
+    private static void scrubException(SentryException exception) {
+        exception.setValue(null);
+        Mechanism mechanism = exception.getMechanism();
+        if (mechanism != null) {
+            mechanism.setDescription(null);
+            mechanism.setHelpLink(null);
+            mechanism.setData(null);
+            mechanism.setMeta(null);
+        }
+        if (exception.getStacktrace() != null && exception.getStacktrace().getFrames() != null) {
+            for (SentryStackFrame frame : exception.getStacktrace().getFrames()) {
+                frame.setVars(null);
+                frame.setContextLine(null);
+                frame.setPreContext(null);
+                frame.setPostContext(null);
+            }
+        }
+    }
+
+    private static void scrubRequest(SentryEvent event) {
+        HttpServletRequest current = currentRequest();
+        if (current == null) {
+            // 요청 밖에서 남은 요청 정보·트랜잭션 이름은 출처를 알 수 없다
+            event.setRequest(null);
+            event.setTransaction(null);
+            return;
+        }
+        // 경로 패턴(/api/accounts/{accountNumber}/deposits)만. 어느 API 인지는 알고 계좌번호는 남지 않는다
+        String pattern = (String) current.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
+        Request request = new Request();
+        request.setMethod(current.getMethod());
+        request.setUrl(pattern);
+        event.setRequest(request);
+        // 패턴이 없을 때 비우지 않으면 SDK 가 실제 URI(계좌번호)로 이름을 짓는다(확인: sentry-spring-7 SpringServletTransactionNameProvider)
+        event.setTransaction(pattern == null ? null : current.getMethod() + " " + pattern);
+    }
+
     private static HttpServletRequest currentRequest() {
         return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes
                 ? attributes.getRequest()
diff --git a/hyunsu/src/main/resources/application.yml b/hyunsu/src/main/resources/application.yml
index 8ea1cd8..a72508e 100644
--- a/hyunsu/src/main/resources/application.yml
+++ b/hyunsu/src/main/resources/application.yml
@@ -54,6 +54,11 @@ sentry:
   # 이것만으로는 개인정보가 다 막히지 않는다. 나머지는 SentryEventScrubber
   send-default-pii: false
   max-breadcrumbs: 0
+  # 켜 두면 죽은 스레드의 예외로 SDK 가 출처 태그 없는 이벤트를 만들고 SentryEventScrubber 가 버린다. 만들지도 않게 끈다
+  # 배치·비동기가 생기면 그 코드가 ErrorReporter 를 부른다
+  enable-uncaught-exception-handler: false
+  # 의존성 목록(모듈 이름·버전). 쓰지 않는다
+  send-modules: false
 
 pocketbank:
   transfer:
```

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `SentryEventScrubberTest`(새 파일) | 전역 SDK 없이 이벤트 객체로 확인한다. 출처가 없거나 모르는 출처면 버린다. 태그·문맥은 허용 목록만 남고 message·extra·fingerprint·logger는 지워진다. 예외는 종류·함수·줄 번호만 남는다. trace 문맥은 ID만 남는다(description·data·tags 제거). 첨부를 비운다. 로그 콜백은 null을 돌려준다. 요청 문맥이 없으면 request·transaction을 지운다. 정제 중 예외가 나면 null을 돌려준다(버림) |
| `SentryReportingTest` | 가짜 컨트롤러가 scope에 계좌번호를 넣는다(태그, extra, contexts, fingerprint). 기존의 "이벤트 어디에도 계좌번호가 없다" 확인이 이것까지 잡는다. 태그는 두 개뿐이고 이벤트 JSON에 `modules`가 없다. 출처 없는 `captureException`은 0건이고, 죽은 스레드 예외 통합이 등록되지 않는다. 클라이언트의 `baggage` 값이 봉투 헤더에 없다(전송기가 헤더도 모은다) |

## 검증

- **`./gradlew check`:** 종료 코드 0. `test` 472개, `sentryTest` 7개 통과
- 기존 확인(4xx 미전송, 500 한 건, 경로 패턴, 원인 예외 메시지 제거, traceId 일치)은 그대로 통과한다
- **서브 에이전트 검증:** 두 번 했다. 두 번 다 MUST FIX 없음. SHOULD IMPROVE 여섯 개 중 5번(클라이언트 baggage가 봉투 헤더에 실림)은 처음에는 재현되지 않았다. 헤더에 `trace`가 실리려면 `public_key`가 필요했다. 넣고 다시 재현한 뒤 막았다

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음 | — |
| SHOULD IMPROVE | trace 문맥을 통째로 허용하면 추적이 켜졌을 때 span의 description(외부 호출 URL)·data가 실린다 | ID만으로 다시 만든다 |
| SHOULD IMPROVE | `os` 허용과 "SDK가 채우는 값이라 안전하다"는 주석이 사실과 다르다 | `os`를 빼고 주석을 고쳤다 |
| SHOULD IMPROVE | 첨부는 설정으로 끌 수 없다 | beforeSend에서 비운다 |
| SHOULD IMPROVE | 로그·메트릭은 직접 부르면 기본 설정에서도 나간다 | 콜백에서 막는다 |
| SHOULD IMPROVE | 클라이언트 baggage가 봉투 헤더에 실린다 | `SentryTracingFilter`를 끄고 테스트를 추가했다 |
| SHOULD IMPROVE | "ErrorReporter가 보낸 것만" 설명이 여러 파일에 있고, 프레임 주석이 오해를 부른다 | 규칙은 scrubber에만 둔다. yml에는 왜 끄는지만 적는다 |
| SHOULD IMPROVE | (두 번째 검증) `SentryTracingFilter`를 끄면 요청마다 새 Sentry trace를 시작하던 곳도 사라진다. 모든 이벤트의 Sentry trace_id가 프로세스 동안 같아진다(개인정보 문제는 아니고 기능 문제) | 요청과 이벤트는 `traceId` 태그로 잇는다고 `SentryConfig`에 적었다. 요청마다 새 trace를 시작하는 필터로 바꾸는 방법도 있지만 지금은 쓰지 않는다 |
| SHOULD IMPROVE | (두 번째 검증) trace 문맥 주석이 실제(ID와 op)와 다르다. 새 SpanContext의 data 확인이 느슨하다. 메트릭 콜백 테스트가 없다. 테스트와 운영 코드에 같은 설명이 있다 | 주석을 고쳤다. `containsOnlyKeys("thread.id", "thread.name")`, 메트릭 테스트를 추가했다. 테스트 쪽 설명은 지웠다 |
| ALTERNATIVE | `sentry.ignored-span-origins: auto.http.spring7.webmvc` 한 줄로 필터를 건너뛰기 | SDK 내부 상수 문자열에 기대고 환경변수로 덮일 수 있다. 같은 이름의 빈으로 대신하는 쪽이 단단하다 |
| ALTERNATIVE | `isKnownSource`를 `Source.fromTag(): Optional`로 / 태그 복사가 한 번 더 일어난다 / 버린 이벤트 로그에 traceId 함께 찍기 / `attach-server-name: false`(호스트 이름) | 동작 차이가 없거나 고객 정보가 아니라 그대로 둔다 |
| DEFER | 레슨 11 대사: message를 통째로 지우는 지금 정책을 바꿔야 한다. 출처를 하나 더하고(대사), 고정 템플릿(`Message.message`)만 남긴다 | 레슨 11 |
| DEFER | 분산 추적(레슨 24)에서 추적을 켜면 trace 문맥과 봉투 헤더(DSC)를 다시 검토한다 | 레슨 24 |
| KEEP | contexts를 복사본 키로 돌며 지우기, 출처 확인을 `ErrorReporter`에 두기, 남는 필드(release, environment, platform, sdk, level, 예외 type·module, 프레임 function·filename·lineno)는 SDK가 클래스와 스택에서 만드는 값이라 고객 입력이 들어갈 자리가 없다 | — |

## 바뀐 파일

```
 M src/main/java/com/pocketbank/shared/ErrorReporter.java
 M src/main/java/com/pocketbank/shared/SentryEventScrubber.java
 M src/main/resources/application.yml
 M src/test/java/com/pocketbank/shared/SentryReportingTest.java
?? src/main/java/com/pocketbank/shared/SentryConfig.java
?? src/test/java/com/pocketbank/shared/SentryEventScrubberTest.java
```

## 남은 작업

- 사용자의 `bootRun`과 다른 Gradle 실행이 모두 끝난 뒤 단독으로 `./gradlew clean check`
- 그다음 거래번호(`transactionId`) 묶음

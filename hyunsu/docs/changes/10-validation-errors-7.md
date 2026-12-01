# 레슨 10 · ④ Sentry

- 범위: 예상 못 한 오류(5xx)만 Sentry로 보낸다. 개인정보는 보내지 않고, 응답·로그와 같은 추적 ID를 태그로 붙인다
- 상태: 커밋 전
- 사용자 결정:
  - SDK를 들이고, DSN이 비어 있으면 보내지 않는다.
  - 처리기(`GlobalExceptionHandler.unexpected`)에서 직접 보낸다.
  - 요청 정보는 남길 것만 고른다(메서드와 경로 패턴).
  - 한 묶음으로 끝낸다.
  - 개인정보 검토 범위(사용자 지정): 500 예외의 메시지, 원인 예외, 요청 정보, Breadcrumb
- 파일:
  - 운영 2개: `GlobalExceptionHandler`, `SentryEventScrubber`(새 파일)
  - 설정 3개: `build.gradle.kts`, `application.yml`, `.env.example`
  - 테스트 1개: `SentryReportingTest`(새 파일)

---

## SDK에서 먼저 확인한 것 (sentry 8.64.0 소스)

| 확인한 것 | 근거 | 그래서 |
|---|---|---|
| 의존성만 넣으면 500이 나도 0건이다 | 자동 수집기 `SentryExceptionResolver`의 순서가 1이다. 우리 처리기 묶음(순서 0)이 모든 예외를 먼저 받는다. 테스트에서도 0건이었다 | 처리기에서 `Sentry.captureException`을 직접 부른다 |
| DSN이 비어 있으면 아무것도 보내지 않는다 | `Sentry.preInitConfigurations`: 빈 DSN이면 SDK를 닫는다 | `dsn: ${SENTRY_DSN:}`. 로컬과 테스트는 기본으로 보내지 않는다 |
| `send-default-pii: false`여도 나가는 것: URL 전체(경로의 계좌번호), 쿼리, 민감 목록 밖의 헤더, 예외 메시지, 요청마다 쌓이는 URI Breadcrumb | `SentryRequestResolver`, `HttpUtils.SENSITIVE_HEADERS`, `SentrySpringFilter`. 테스트에서 실제로 실렸다(아래 재현) | `SentryEventScrubber` |
| 추적 ID 태그 | `ContextTagsEventProcessor`가 MDC 값 중 `context-tags`에 적은 것을 태그로 붙인다 | `context-tags: traceId` |
| Logback 연동은 스타터에 없다 | 스타터 pom에 `sentry-logback`이 없다 | ERROR 로그가 따로 이벤트가 되지 않는다(중복 없음) |
| 버전 | 8.66.0은 2026-11-25 릴리스라 이 시점에 6일밖에 안 됐다. 8.64.0은 2026-11-11 | 8.64.0 |

## 전송 방식 비교 (사용자 결정)

| 방식 | 장점 | 단점 | 판단 |
|---|---|---|---|
| **처리기에서 직접 `captureException`** | 이미 "예상 못 한 오류"를 가르는 단 한 곳이다. 4xx와 락 충돌은 구조상 가지 않는다 | HTTP 밖의 오류(배치, 비동기)는 따로 보내야 한다 | **채택** |
| ERROR 로그 → Sentry(`sentry-logback`) | HTTP 밖 오류도 잡는다 | Hikari·Spring 내부 ERROR까지 가고, 로그 줄이 Breadcrumb로 쌓인다 | 배치가 생기면 다시 본다 |
| Sentry 수집기를 우리 처리기 앞에 두기 | 설정만 바꾸면 된다 | Spring 기본 4xx 예외를 전부 제외 목록에 적어야 한다. 하나라도 빠지면 정상 거부가 알림으로 간다 | 안 씀 |

`Sentry.captureException`(static)과 주입받은 `IScopes`는 결과가 같다. 주입되는 빈이 `ScopesAdapter`이고 static에 위임한다(서브 에이전트 확인).

## 지우는 것과 남기는 것 (`SentryEventScrubber`)

| 항목 | 처리 | 이유 |
|---|---|---|
| 예외 메시지(원인 체인 전체) | 지운다. 종류와 스택은 남긴다 | SQL 오류의 `Key (account_number)=(...)`. 전체 내용은 추적 ID로 로그에서 본다 |
| 요청 | 메서드와 경로 패턴(`/api/accounts/{accountNumber}/deposits`)만 새로 만든다 | 어느 API인지는 알 수 있고 계좌번호는 남지 않는다. SDK가 새 필드를 실어도 들어오지 않는다 |
| 트랜잭션 이름 | `메서드 + 패턴`. 패턴이 없으면 비운다 | 패턴이 없으면 SDK가 실제 URI로 이름을 짓는다(`SpringServletTransactionNameProvider`) |
| Breadcrumb, user | 지운다 | yml의 `max-breadcrumbs: 0`은 환경변수로 덮일 수 있다 |
| 성능 추적(트랜잭션) | 보내지 않는다(`beforeSendTransaction` → null) | 트랜잭션은 `beforeSend`를 지나지 않고 전체 URL과 헤더를 싣는다. `SENTRY_TRACES_SAMPLE_RATE` 하나로 켜진다 |
| message, extra, contexts, tags | 그대로 둔다 | 지금은 traceId 태그와 런타임 정보뿐이다. 나중에 `captureMessage`를 직접 쓸 때 문구에 입력값을 넣지 않는다(주석에 적었다) |

- `beforeSend`는 요청 스레드에서 동기로 돈다. 그래서 `RequestContextHolder`와 MDC를 쓸 수 있다(서브 에이전트 확인, `SentryClient`).
- 지우는 방식(알려진 위험 필드를 고른다) 대신 남길 것만 고르는 방식을 택했다. SDK의 `data-collection` 옵션도 있지만, 하나라도 설정하면 다른 수집 기본값(사용자 정보, 요청 본문 등)이 켜짐으로 바뀐다(서브 에이전트 확인, `DataCollectionResolver`).

```diff
diff --git a/hyunsu/.env.example b/hyunsu/.env.example
index e5a0ffd..b1e128b 100644
--- a/hyunsu/.env.example
+++ b/hyunsu/.env.example
@@ -10,3 +10,7 @@ POSTGRES_PORT=55432
 # 거래 내역 커서 암호화 키(AES-256, Base64 32바이트). 직접 만들어 넣는다: openssl rand -base64 32
 # 따옴표·export 없이 KEY=값 으로 쓴다. 앱이 이 파일을 properties 형식으로도 읽어 따옴표까지 값이 된다
 POCKETBANK_CURSOR_KEY=
+# Sentry 프로젝트 DSN. 비워 두면 오류를 보내지 않는다(로컬 기본)
+SENTRY_DSN=
+# Sentry 에서 운영·개발 오류를 나눠 본다. 빈 값으로 두지 않는다(키가 있으면 yml 의 기본값 local 이 쓰이지 않는다)
+SENTRY_ENVIRONMENT=local
diff --git a/hyunsu/build.gradle.kts b/hyunsu/build.gradle.kts
index 7ed35c0..748fb05 100644
--- a/hyunsu/build.gradle.kts
+++ b/hyunsu/build.gradle.kts
@@ -31,6 +31,10 @@ extra["springModulithVersion"] = "2.1.1"
 // 7.8·7.8.2 는 2026-11-26 발표라 레슨 7 시점(2026-11-27)에 너무 새것이었다
 val querydslVersion = "7.7"
 
+// Spring Boot 4 용 스타터(sentry-spring-boot-4-starter, 확인: Maven Central). 8.66.0 은 레슨 10 ④ 시점(2026-12-01)에
+// 6일 된 것이라 20일 된 8.64.0(2026-11-11)을 쓴다
+val sentryVersion = "8.64.0"
+
 dependencies {
     implementation("org.springframework.boot:spring-boot-starter-data-jpa")
     implementation("org.springframework.boot:spring-boot-starter-flyway")
@@ -47,6 +51,7 @@ dependencies {
     testImplementation("org.testcontainers:testcontainers-postgresql")
     testImplementation("org.springframework.boot:spring-boot-resttestclient")
     implementation("org.springframework.modulith:spring-modulith-starter-core")
+    implementation("io.sentry:sentry-spring-boot-4-starter:$sentryVersion")
     implementation("io.github.openfeign.querydsl:querydsl-jpa:$querydslVersion") {
         // querydsl-core 가 리액티브 조회용으로 reactor-core 를 끌고 온다(확인: dependencyInsight). JPA 조회는 쓰지 않는다
         exclude(group = "io.projectreactor")
@@ -70,6 +75,8 @@ tasks.withType<Test> {
         val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
         environment("POCKETBANK_CURSOR_KEY", Base64.getEncoder().encodeToString(key))
     }
+    // 개발자가 .env 에 DSN 을 채워도 테스트의 500 이 실제 Sentry 로 가지 않게 한다. 환경변수가 .env(설정 파일)보다 우선한다
+    environment("SENTRY_DSN", "")
     // 개발자 PC 가 KST 여도 테스트가 UTC 로 돌게
     jvmArgs("-Duser.timezone=UTC")
     finalizedBy(tasks.jacocoTestReport)
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java b/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
index 7484a6e..6d9fe31 100644
--- a/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
@@ -1,5 +1,6 @@
 package com.pocketbank.shared;
 
+import io.sentry.Sentry;
 import jakarta.validation.ConstraintViolation;
 import java.sql.SQLException;
 import java.util.ArrayList;
@@ -155,6 +156,8 @@ class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
         String traceId = Objects.requireNonNullElseGet(
                 MDC.get(TraceIdFilter.MDC_KEY), () -> UUID.randomUUID().toString());
         log.error("unexpected error traceId={}", traceId, e);
+        // 예상 못 한 오류만 여기까지 온다. 업무 오류·검증 오류·락 충돌은 위 처리기에서 끝나 보내지 않는다
+        Sentry.captureException(e);
         return json(statusCode, headers, ApiResponse.failure(ErrorCode.INTERNAL_ERROR, Map.of("traceId", traceId)));
     }
 
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/SentryEventScrubber.java b/hyunsu/src/main/java/com/pocketbank/shared/SentryEventScrubber.java
new file mode 100644
index 0000000..bafc155
--- /dev/null
+++ b/hyunsu/src/main/java/com/pocketbank/shared/SentryEventScrubber.java
@@ -0,0 +1,56 @@
+package com.pocketbank.shared;
+
+import io.sentry.Hint;
+import io.sentry.SentryEvent;
+import io.sentry.SentryOptions;
+import io.sentry.protocol.Request;
+import io.sentry.protocol.SentryTransaction;
+import jakarta.servlet.http.HttpServletRequest;
+import org.springframework.stereotype.Component;
+import org.springframework.web.context.request.RequestContextHolder;
+import org.springframework.web.context.request.ServletRequestAttributes;
+import org.springframework.web.servlet.HandlerMapping;
+
+// Sentry 로 나가기 직전의 마지막 관문. 처리기의 captureException 뿐 아니라 SDK 가 스스로 잡는 이벤트(죽은 스레드의 예외 등)도 지난다
+// send-default-pii 를 꺼도 URL 전체(경로의 계좌번호)·쿼리·민감 목록 밖의 헤더·예외 메시지·Breadcrumb 의 URI 가 실린다(확인: SentryReportingTest)
+// 요청 정보는 남길 것만 고른다(레슨 10 ④ 사용자 결정). message·extra·contexts·tags 는 그대로 지나가니, 직접 쓰는 문구에 입력값을 넣지 않는다
+// yml 의 max-breadcrumbs: 0 과 추적 꺼짐은 환경변수(SENTRY_MAX_BREADCRUMBS, SENTRY_TRACES_SAMPLE_RATE)로 덮인다. 그래도 여기서 막는다
+@Component
+class SentryEventScrubber implements SentryOptions.BeforeSendCallback, SentryOptions.BeforeSendTransactionCallback {
+
+    @Override
+    public SentryEvent execute(SentryEvent event, Hint hint) {
+        // 예외 종류와 스택만 남긴다. 메시지는 SQL 오류의 "Key (account_number)=(...)"처럼 입력값을 담는다. 전체 내용은 traceId 로 로그에서 본다
+        if (event.getExceptions() != null) {
+            event.getExceptions().forEach(exception -> exception.setValue(null));
+        }
+        HttpServletRequest current = currentRequest();
+        if (current == null) {
+            event.setRequest(null);
+        } else {
+            // 경로 패턴(/api/accounts/{accountNumber}/deposits)만. 어느 API 인지는 알고 계좌번호는 남지 않는다
+            String pattern = (String) current.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
+            Request request = new Request();
+            request.setMethod(current.getMethod());
+            request.setUrl(pattern);
+            event.setRequest(request);
+            // 패턴이 없을 때 비우지 않으면 SDK 가 실제 URI(계좌번호)로 이름을 짓는다(확인: sentry-spring-7 SpringServletTransactionNameProvider)
+            event.setTransaction(pattern == null ? null : current.getMethod() + " " + pattern);
+        }
+        event.setBreadcrumbs(null);
+        event.setUser(null);
+        return event;
+    }
+
+    // 성능 추적(트랜잭션)은 보내지 않는다. 예상 못 한 오류만 보낸다(사용자 결정). 트랜잭션은 beforeSend 를 지나지 않고 전체 URL·헤더를 싣는다
+    @Override
+    public SentryTransaction execute(SentryTransaction transaction, Hint hint) {
+        return null;
+    }
+
+    private static HttpServletRequest currentRequest() {
+        return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes
+                ? attributes.getRequest()
+                : null;
+    }
+}
diff --git a/hyunsu/src/main/resources/application.yml b/hyunsu/src/main/resources/application.yml
index 922c5cf..564db8d 100644
--- a/hyunsu/src/main/resources/application.yml
+++ b/hyunsu/src/main/resources/application.yml
@@ -46,6 +46,17 @@ logging:
     # 로그 줄마다 요청의 추적 ID(TraceIdFilter)를 찍는다. Spring Boot 기본 로그 형식의 상관 ID 자리에 들어간다
     correlation: "[%X{traceId:-}] "
 
+# 오류는 GlobalExceptionHandler 가 직접 보낸다. SDK 의 자동 수집기(SentryExceptionResolver, 순서 1)는 우리 처리기(순서 0)가 모든 예외를 먼저 받아 아무것도 못 받는다(확인: 소스)
+sentry:
+  # 비어 있으면 SDK 가 꺼져 아무것도 보내지 않는다(확인: sentry 8.64.0 Sentry.preInitConfigurations)
+  dsn: ${SENTRY_DSN:}
+  environment: ${SENTRY_ENVIRONMENT:local}
+  # 이것만으로는 개인정보가 다 막히지 않는다. 나머지는 SentryEventScrubber
+  send-default-pii: false
+  max-breadcrumbs: 0
+  # MDC 의 traceId 를 태그로. 응답·로그와 같은 값으로 Sentry 에서 찾는다
+  context-tags: traceId
+
 pocketbank:
   transfer:
     # 계좌당 하루(한국 날짜 00:00~24:00)에 보낼 수 있는 이체 합계(원). 출금은 넣지 않는다(레슨 8 사용자 결정)
```

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `SentryReportingTest`(새 파일) | 실제 앱 컨텍스트에 가짜 DSN과 메모리 전송기를 쓴다. 추적과 Breadcrumb를 일부러 켜서 환경변수가 yml을 덮은 운영 상황을 흉내 낸다 |
| | 500이면 이벤트가 한 건이고, 태그의 traceId가 응답 `X-Trace-Id`와 같다. 원인 체인의 예외 종류(`IllegalStateException`, `SQLException`)가 남는다 |
| | 이벤트 JSON 어디에도 계좌번호, 쿼리 값, 헤더 값, SQL이 없다. request는 `{method, url=패턴}`뿐이다. 예외 메시지, Breadcrumb, user가 없고, 트랜잭션도 나가지 않는다 |
| | 업무 오류(404 `ACCOUNT_NOT_FOUND`), 요청 검증 오류(400 `INVALID_REQUEST`), 락 충돌(409 `CONCURRENT_TRANSACTION`)은 응답 code까지 확인하고, 이벤트와 트랜잭션이 0건인지 본다 |

- **Sentry는 전역 상태다.** DSN이 빈 컨텍스트가 뜨면 전역 SDK를 닫는다. 그래서 이 테스트는 자기만 쓰는 설정으로 컨텍스트를 따로 띄운다. JUnit 병렬 실행을 켜지 않아 테스트 클래스는 차례로 돌고, 이 클래스가 도는 동안 다른 컨텍스트가 뜨지 않는다.
- 이 클래스가 끝난 뒤에도 캐시된 다른 컨텍스트에서 난 500은 같은 메모리 전송기로 들어간다. 네트워크로는 나가지 않는다(서브 에이전트 확인).
- `build.gradle.kts`의 테스트 작업에 `SENTRY_DSN=""`를 준다. 개발자가 `.env`에 DSN을 채워도 테스트에서 난 500이 실제 Sentry로 가지 않는다. 환경변수가 설정 파일(`.env` 포함)보다 우선한다.

## 검증

- **재현 → 수정:**
  1. 의존성과 설정만 넣었을 때: 이벤트 0건으로 실패 → 처리기에서 보내게 하자 통과
  2. 보낸 이벤트에 `url: http://localhost:…/test/accounts/100-24681357/fail`, `query_string: memo=…`, 임의 헤더 `X-Customer-Note` 값, 예외 메시지 두 개(SQL·계좌번호)가 실려 실패 → `SentryEventScrubber`로 통과
  3. 추적과 Breadcrumb를 환경변수처럼 켜자 트랜잭션 3건이 나가고 이벤트 Breadcrumb에 계좌번호가 실려 실패 → Breadcrumb 지우기와 `beforeSendTransaction`으로 통과
- **`./gradlew check`:** 종료 코드 0, 테스트 464개 통과
- **서브 에이전트 검증:** 두 번 했다. 처음에는 SDK 소스로 이벤트 필드를 하나씩 확인했고, 고친 뒤 다시 확인했다. 오류 이벤트의 envelope 헤더(baggage)에도 URL로 지은 트랜잭션 이름은 실리지 않는다(`Baggage.isHighQualityTransactionName`).

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음. 지금 설정으로는 네 가지(메시지, 원인, 요청, Breadcrumb) 모두 나가지 않는다 | — |
| SHOULD IMPROVE | 환경변수(`SENTRY_TRACES_SAMPLE_RATE`, `SENTRY_MAX_BREADCRUMBS`)가 yml을 덮으면 트랜잭션(전체 URL·헤더)과 URI Breadcrumb가 나간다 | 재현 후 scrubber에서 막았다 |
| SHOULD IMPROVE | scrubber 주석의 "남길 것만 고른다"가 이벤트 전체로 읽힌다 | 요청 정보에만 해당한다고 범위를 적었다 |
| SHOULD IMPROVE | 같은 설명이 처리기, yml, scrubber 세 곳에 있었다 | 각자 한 곳에만 둔다 |
| SHOULD IMPROVE | 보내지 않는 경우의 테스트가 응답을 확인하지 않았다. 경로가 틀려 404가 나도 통과한다 | 응답 code까지 확인한다 |
| SHOULD IMPROVE | `.env.example`에 `SENTRY_ENVIRONMENT`가 없었다 / 테스트가 `.env`의 DSN을 읽어 실제 Sentry로 보낼 수 있다 | `SENTRY_ENVIRONMENT=local`을 넣었다(빈 값이면 yml 기본값이 쓰이지 않는다) / 테스트 작업에 `SENTRY_DSN=""` |
| SHOULD IMPROVE | (두 번째 검증) yml, 처리기, 테스트에 scrubber 설명이 아직 겹쳤다 | 규칙이 사는 곳(처리기, scrubber)에만 두고 나머지는 가리키기만 한다 |
| ALTERNATIVE | SDK의 `data-collection` 옵션, Sentry 서버 쪽 Data Scrubbing(2차 방어선), `IScopes` 주입 | 위 설명 참고 |
| ALTERNATIVE | 추적이 켜지면 트랜잭션을 만든 뒤 전송 직전에 버린다. 비용까지 없애려면 배포 설정에 `SENTRY_TRACES_SAMPLE_RATE`가 없는지 검사한다(이 속성이 없으면 추적 빈 자체가 뜨지 않는다) | 콜백은 안전망으로 유지 |
| DEFER | 필터나 Tomcat 단계에서 난 5xx(`TraceIdFilter`, `JsonErrorReportValve`)와 HTTP 밖 실패(배치, 비동기, 아웃박스)는 보고 경로가 없다 | 그런 코드가 생길 때 |
| DEFER | "DSN이 비면 보내지 않는다"를 자동 테스트로 보장하지 않는다(전역 상태라 순서에 의존한다). 소스와, DSN 없는 컨텍스트로 도는 나머지 테스트로 확인했다 | — |
| DEFER | 외부 API를 부르는 레슨에서 `sentry.trace-propagation-targets`를 확인한다. 나가는 요청에 `sentry-trace`·`baggage` 헤더가 붙는지 본다(확인 안 함) | 외부 연동 레슨 |
| DEFER | 나중에 `sentry-logback`을 넣거나 `exception-resolver-order`를 0 이하로 바꾸면 이벤트가 두 번 간다 | 그때 |
| KEEP | 처리기에서 직접 보내기, 빈 DSN이면 꺼짐, 8.64.0, 테스트 격리, `send-default-pii: false` 명시(기본값과 같지만 의도를 남긴다) | — |

## 바뀐 파일

```
 M .env.example
 M build.gradle.kts
 M src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
 M src/main/resources/application.yml
?? src/main/java/com/pocketbank/shared/SentryEventScrubber.java
?? src/test/java/com/pocketbank/shared/SentryReportingTest.java
```

## 남은 작업

레슨 10이 끝났다. 다음은 레슨 11(대사). 돈 이상 징후를 `captureMessage`로 보낼 때 문구에 계좌번호를 넣지 않는다

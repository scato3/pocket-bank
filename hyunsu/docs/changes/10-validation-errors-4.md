# 레슨 10 · ②-c Tomcat이 막는 요청도 ApiResponse JSON

- 범위: 스프링까지 오지 않고 Tomcat이 먼저 거절하는 요청(경로의 NUL·깨진 UTF-8 등)의 오류 본문을 `ApiResponse` JSON으로. 상태 → 코드 매핑을 스프링 MVC와 공유
- 상태: 커밋 전
- 사용자 결정:
  - Tomcat이 막는 요청도 `ApiResponse`로(②-b 때)
  - 상태 → 코드 매핑을 `HttpErrorCodeMapper`로 분리해 Tomcat 밸브와 스프링 MVC가 같은 정책을 쓴다
  - 밸브가 손대지 않아야 하는 응답(정상, 본문 있음, `sendError` 없이 상태만, 이미 보고됨)을 테스트하고, `setErrorReported` 조건을 빼면 실패하는지 변이로 확인
  - Tomcat 오류와 스프링 MVC 오류의 JSON 구조가 같은지 테스트
  - 범위 밖: Boot `/error`(BasicErrorController) 응답, 인증·인가 오류, Tomcat 수준 traceId
- 파일: 운영 4개(새 `JsonErrorReportValve`·`TomcatErrorPageConfig`·`HttpErrorCodeMapper`, `GlobalExceptionHandler`), 테스트 3개(새 `JsonErrorReportValveTest`, 새 `org.apache.coyote.CoyoteTestSupport`, `AccountControllerTest`)

---

## 재현

```
GET /api/accounts/100-%00/transactions     → 400 text/html "HTTP Status 400 – Bad Request … Apache Tomcat/11.0.27"
GET /api/accounts/100-%FF%FE/transactions  → 같음
```

Tomcat은 경로를 해석하다 실패하면(`CoyoteAdapter.postParseRequest`) `sendError(400)`만 하고 파이프라인을 계속 진행해, 호스트의 오류 밸브(`ErrorReportValve`)가 본문을 쓴다. 기본 밸브는 서버 이름·버전이 든 HTML을 쓴다. 이 요청은 스프링에 오지 않아 `GlobalExceptionHandler`가 손댈 수 없다.

## 수정

- **호스트의 오류 밸브 클래스를 바꾼다:** `StandardHost.setErrorReportValveClass(JsonErrorReportValve)`. 호스트는 시작할 때 이 이름으로 밸브를 만든다(Boot가 컨텍스트를 호스트에 붙인 뒤 컨텍스트 커스터마이저를 실행해, 커스터마이저에서 호스트를 바꿀 수 있다 — Boot 4.1.2·Tomcat 11.0.27 소스로 확인).
- **매핑 공유(`HttpErrorCodeMapper`):** 404 → `NOT_FOUND`, 405 → `METHOD_NOT_ALLOWED`, 5xx → `INTERNAL_ERROR`, 그 밖 → `INVALID_REQUEST`. 두 곳이 따로 정하면 같은 404가 다른 code가 된다. 스프링 쪽은 5xx를 먼저 `unexpected()`(traceId)로 보내 이 매핑의 5xx 분기에 닿지 않아 동작이 바뀌지 않는다.
- **건너뛰는 조건은 부모 `ErrorReportValve.report`와 같다:** 오류 상태가 아님, 본문이 이미 쓰임(스프링이 `ApiResponse`를 쓴 경우), 보고할 오류가 아님(`sendError` 없이 상태만) 또는 이미 보고함(`setErrorReported`), 연결이 끊김(`IS_IO_ALLOWED`, 초기값 `false`도 부모와 같다).

```java
package com.pocketbank.shared;

import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.valves.ErrorReportValve;
import org.apache.coyote.ActionCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import tools.jackson.databind.json.JsonMapper;

// 스프링까지 오지 않고 Tomcat 이 먼저 거절한 요청(경로의 NUL·깨진 UTF-8 등)의 오류 본문을 ApiResponse JSON 으로 쓴다(레슨 10)
// 기본 ErrorReportValve 는 서버 이름·버전이 든 HTML 을 쓴다. 클라이언트는 오류 형식이 하나여야 code 로 분기할 수 있다
// 스프링 빈이 아니다(Tomcat 이 만든다, TomcatErrorPageConfig). 그래서 주입 대신 자기 JsonMapper 를 둔다
// 함정: 웹 응답 JsonMapper 의 출력 설정(예: null 필드 빼기)을 바꾸면 이 본문과 형식이 어긋난다. 그때 여기도 맞춘다
public class JsonErrorReportValve extends ErrorReportValve {

    private static final Logger log = LoggerFactory.getLogger(JsonErrorReportValve.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    // 부모(ErrorReportValve.report)와 같은 조건으로 건너뛴다: 오류 상태가 아님, 본문이 이미 쓰임(스프링이 ApiResponse 를 쓴 경우),
    // 보고할 오류가 아님(sendError 없이 상태만 정한 응답) 또는 이미 보고함(setErrorReported 가 둘 다 false), 연결이 끊겨 쓸 수 없음
    @Override
    protected void report(Request request, Response response, Throwable throwable) {
        int status = response.getStatus();
        if (status < 400 || response.getContentWritten() > 0 || !response.setErrorReported()) {
            return;
        }
        AtomicBoolean ioAllowed = new AtomicBoolean(false);
        response.getCoyoteResponse().action(ActionCode.IS_IO_ALLOWED, ioAllowed);
        if (!ioAllowed.get()) {
            return;
        }
        ErrorCode code = HttpErrorCodeMapper.toErrorCode(HttpStatusCode.valueOf(status));
        try {
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            Writer writer = response.getReporter();
            if (writer != null) {
                writer.write(JSON.writeValueAsString(ApiResponse.failure(code)));
                response.finishResponse();
            }
        } catch (IOException | IllegalStateException e) {
            // 오류 응답 쓰기마저 실패했다. 다시 던져도 부모 invoke 가 삼켜 원인을 남기는 게 전부다
            log.warn("failed to write JSON error response, status={}", status, e);
        }
    }
}
```

```java
package com.pocketbank.shared;

import org.springframework.http.HttpStatusCode;

// 따로 오류 코드를 정하지 않은 HTTP 상태를 code 로 옮긴다. 스프링 MVC 기본 예외(GlobalExceptionHandler)와
// Tomcat 이 먼저 거절한 요청(JsonErrorReportValve)이 같은 정책을 쓴다. 두 곳이 따로 정하면 같은 404 가 다른 code 가 된다
// 415·406 처럼 코드를 두지 않은 4xx 는 HTTP 상태는 그대로 두고 code 만 묶는다
final class HttpErrorCodeMapper {

    private HttpErrorCodeMapper() {}

    static ErrorCode toErrorCode(HttpStatusCode statusCode) {
        if (statusCode.is5xxServerError()) {
            return ErrorCode.INTERNAL_ERROR;
        }
        return switch (statusCode.value()) {
            case 404 -> ErrorCode.NOT_FOUND;
            case 405 -> ErrorCode.METHOD_NOT_ALLOWED;
            default -> ErrorCode.INVALID_REQUEST;
        };
    }
}
```

```java
package com.pocketbank.shared;

import org.apache.catalina.core.StandardHost;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

// Tomcat 호스트의 오류 본문 작성기를 JSON 으로 바꾼다(JsonErrorReportValve)
// 호스트는 이 클래스 이름으로 오류 밸브를 만든다(StandardHost.errorReportValveClass). 기본은 HTML 을 쓰는 ErrorReportValve 다
@Configuration(proxyBeanMethods = false)
class TomcatErrorPageConfig {

    @Bean
    WebServerFactoryCustomizer<TomcatServletWebServerFactory> jsonErrorReportValve() {
        return factory -> factory.addContextCustomizers(context -> {
            if (context.getParent() instanceof StandardHost host) {
                host.setErrorReportValveClass(JsonErrorReportValve.class.getName());
            }
        });
    }
}
```

## 테스트 설계

- **밸브 단위 테스트:** "본문이 이미 쓰인 오류 응답", "이미 보고된 오류"는 실제 요청으로 만들기 어려워 Tomcat 응답 객체를 직접 만들어 `report()`를 부른다. 부모 `invoke`처럼 `sendError` 뒤 `setSuspended(false)`를 한다. 대조군(`sendError(400)`이면 JSON을 씀)을 둬 나머지 "건드리지 않는다" 테스트가 헛돌지 않게 한다.
- **테스트 전용 도우미를 Tomcat 패키지에(`org.apache.coyote.CoyoteTestSupport`):** coyote `Response`의 연결 훅(`setHook`)이 패키지 전용이고 클래스가 `final`이다. 훅이 없으면 "입출력 가능?"이 늘 거짓이라 모든 경우가 그 앞에서 건너뛰어 테스트가 아무것도 확인하지 못한다(조건을 지워도 통과). Tomcat jar는 봉인(sealed)되지 않았고 테스트는 클래스패스로 돌아 같은 패키지에 둘 수 있다. 모듈 패스로 바꾸면 깨진다(그때는 리플렉션으로).
- **구조 비교:** 같은 키 집합(순서는 계약이 아니라 집합으로), `code`·`message`는 문자열, `data`는 null.

| 다른 방식 | 판단 |
|---|---|
| `showServerInfo=false`·`showReport=false` | 서버 정보만 가리고 HTML 형식은 남는다 |
| 앞단 게이트웨이·로드밸런서에서 막기 | 운영에서는 보통 앞단이 먼저 막는다. 앱 단독으로도 형식을 지킨다 |
| 테스트 도우미 대신 리플렉션(`setHook` + `setAccessible`) | 분할 패키지를 피하지만 메서드 이름이 문자열이라 깨지기 쉽다 |
| 매퍼가 `int`를 받기 | 밸브에서 `HttpStatusCode` 변환이 빠진다. 스프링 쪽이 `HttpStatusCode`를 써 지금 모양을 둔다 |

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java b/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
index d02708a..8baee9b 100644
--- a/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
@@ -104,7 +104,7 @@ class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
         if (statusCode.is5xxServerError()) {
             return unexpected(ex, statusCode, headers);
         }
-        return json(statusCode, headers, ApiResponse.failure(toErrorCode(statusCode)));
+        return json(statusCode, headers, ApiResponse.failure(HttpErrorCodeMapper.toErrorCode(statusCode)));
     }
 
     // 응답에는 고정 문구만 싣는다. 예외 메시지에 SQL·내부 값이 들어 있을 수 있다
@@ -127,13 +127,4 @@ class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
     private static ResponseEntity<Object> json(HttpStatusCode statusCode, Object body) {
         return json(statusCode, new HttpHeaders(), body);
     }
-
-    // 415·406 처럼 따로 코드를 두지 않은 4xx 는 HTTP 상태는 그대로 두고 code 만 묶는다
-    private static ErrorCode toErrorCode(HttpStatusCode statusCode) {
-        return switch (statusCode.value()) {
-            case 404 -> ErrorCode.NOT_FOUND;
-            case 405 -> ErrorCode.METHOD_NOT_ALLOWED;
-            default -> ErrorCode.INVALID_REQUEST;
-        };
-    }
 }
```

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `JsonErrorReportValveTest` (새) | `sendError(400)`이면 JSON `INVALID_REQUEST`(대조군) / 정상 응답, 본문이 이미 쓰인 오류 응답, `sendError` 없이 상태만(401), 이미 보고된 오류는 건드리지 않음 |
| `CoyoteTestSupport` (새, `org.apache.coyote`) | 입출력 가능 훅 |
| `AccountControllerTest` | 실제 Tomcat: 경로의 NUL·깨진 UTF-8 → 400 JSON `INVALID_REQUEST`, 본문에 "tomcat" 없음 / Tomcat 오류와 스프링 MVC 오류(`INVALID_ACCOUNT_NUMBER`)의 JSON 구조가 같다 |

## 검증

- **재현 → 수정:** `text/html` → JSON `INVALID_REQUEST`
- **변이:** `setErrorReported` 조건을 빼면 "상태만"·"이미 보고됨" 두 테스트만 실패 → 되돌림
- **`./gradlew check --rerun-tasks`:** 종료 코드 0, 테스트 445개 통과

| 구분 | 내용 | 처리 |
|---|---|---|
| 사용자 검토 | 매핑 분리, `AtomicBoolean` 초기값, 손대지 않는 응답 테스트, 변이, 구조 비교 | 모두 반영 |
| MUST FIX | 없음 | — |
| SHOULD IMPROVE | 주석이 "sendError 없이 상태만"을 "이미 보고함"의 예로 적음(실제로는 "보고할 오류가 아님") / 구조 비교가 키 순서에 기대고 스프링 쪽 타입을 안 봄 | 주석 고침, 집합 비교 + 양쪽 타입 확인 |
| ALTERNATIVE | 위 표 | — |
| DEFER | 999를 넘는 상태 코드면 `HttpStatusCode.valueOf`가 예외(이미 보고 표시 뒤라 빈 본문) — 앱이 그런 상태를 쓰지 않는다 / Tomcat 5xx에는 traceId 없음 / Boot `/error`·인증 오류는 범위 밖 | 이후 |
| KEEP | 스프링 쪽 동작 변화 없음(5xx는 먼저 `unexpected()`), 오류 응답 쓰기 실패는 warn 로그, 자기 `JsonMapper`(웹 출력 설정을 바꾸면 맞춰야 한다는 함정 주석) | — |

## 바뀐 파일

```
 M ROADMAP.md
 M docs/changes/10-validation-errors.md
 M src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
 M src/test/java/com/pocketbank/channel/api/AccountControllerTest.java
?? docs/changes/10-validation-errors-4.md
?? src/main/java/com/pocketbank/shared/HttpErrorCodeMapper.java
?? src/main/java/com/pocketbank/shared/JsonErrorReportValve.java
?? src/main/java/com/pocketbank/shared/TomcatErrorPageConfig.java
?? src/test/java/com/pocketbank/shared/JsonErrorReportValveTest.java
?? src/test/java/org/
 M ROADMAP.md
 M docs/changes/10-validation-errors.md
```

## 남은 작업

③ 요청 traceId(필터 + MDC + 응답 헤더) + 거부 사유 로그 → ④ Sentry

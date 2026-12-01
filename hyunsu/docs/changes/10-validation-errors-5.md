# 레슨 10 · ③-a 요청 추적 ID (traceId)

- 범위: 요청마다 추적 ID를 만들어 로그(MDC)·모든 응답의 `X-Trace-Id` 헤더·500 응답 본문에 같은 값으로. 거부 사유 로그는 ③-b
- 상태: 커밋 전
- 사용자 결정: 직접 만든 필터 + MDC(서비스 간 분산 추적은 레슨 24) / 모든 응답에 `X-Trace-Id` 헤더(본문 형식은 그대로, 500의 `data.traceId`는 같은 값)
- 파일: 운영 3개(새 `TraceIdFilter`, `GlobalExceptionHandler`, `application.yml`), 테스트 3개(새 `TraceIdFilterTest`, `AccountControllerTest`, `AccountControllerErrorTest`)

---

## 실제 흐름

```
GET /api/accounts/100-…01/transactions            → 200, X-Trace-Id: 6f1c…
POST …/withdrawals (잔액 부족)                      → 422, X-Trace-Id: 9a02…
로그: INFO … [9a02…] … business error code=INSUFFICIENT_BALANCE
고객: "오류 화면에 9a02… 가 나왔어요" → 로그에서 9a02… 로 그 요청의 줄을 모두 찾는다
```

## 전과 비교

- **전:** 추적 ID는 500일 때만 그 자리에서 새로 만들어 본문(`data.traceId`)과 ERROR 로그 한 줄에만 있었다. 422 같은 업무 오류나 정상 요청은 어느 로그 줄이 그 요청인지 알 길이 없었다.
- **후:** 필터가 요청 시작에 한 번 만든다. 로그 줄마다 `[traceId]`(Boot 기본 로그 형식의 상관 ID 자리, `logging.pattern.correlation`), 모든 응답에 `X-Trace-Id` 헤더, 500 본문의 `data.traceId`도 같은 값.

```java
package com.pocketbank.shared;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

// 요청마다 추적 ID 를 만들어 로그(MDC)·응답 헤더·500 응답 본문에 같은 값으로 쓴다(레슨 10 사용자 결정: 직접 만든 필터 + MDC)
// 고객이 응답 헤더의 값을 알려 주면 그 요청의 로그를 모두 찾는다. 서비스 간 분산 추적(W3C traceparent)은 레슨 24
// 클라이언트가 보낸 추적 ID 는 받지 않는다. 남이 정한 값이 로그에 섞이면 다른 요청과 겹치거나 로그를 어지럽힐 수 있다
// 가장 먼저 돈다. 뒤 필터·컨트롤러가 남기는 로그에도 찍히게 한다
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class TraceIdFilter extends OncePerRequestFilter {

    static final String HEADER = "X-Trace-Id";
    static final String MDC_KEY = "traceId";

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String traceId = UUID.randomUUID().toString();
        MDC.put(MDC_KEY, traceId);
        // 본문을 쓰기 전에 단다. 응답이 확정(commit)된 뒤에는 헤더를 붙일 수 없다
        response.setHeader(HEADER, traceId);
        try {
            chain.doFilter(request, response);
        } finally {
            // 스레드는 풀로 돌아가 다른 요청을 처리한다. 지우지 않으면 다음 요청 로그에 이 ID 가 남는다
            MDC.remove(MDC_KEY);
        }
    }
}
```

- **클라이언트가 보낸 ID는 받지 않는다:** 남이 정한 값이 로그에 섞이면 다른 요청과 겹치거나 로그를 어지럽힐 수 있다. UUID v4(122비트 난수)라 겹칠 걱정이 없다.
- **헤더는 처리 전에:** 응답이 확정된 뒤에는 헤더를 붙일 수 없다.
- **MDC는 `finally`에서 자기 키만 지운다:** 요청 스레드는 풀로 돌아가 다음 요청을 처리한다. 지우지 않으면 다음 요청의 로그에 앞 요청 ID가 찍힌다. `clear` 대신 `remove`라 다른 MDC 값은 건드리지 않는다.

| 다른 방식 | 판단 |
|---|---|
| Micrometer Tracing + OpenTelemetry | W3C traceparent로 서비스 간에도 이어진다. 레슨 24에서 들이면 MDC 키(`traceId`)와 `logging.pattern.correlation`을 그쪽이 쓰므로 이 필터를 다시 정한다 |
| 오류 응답 본문에도 `data.traceId` | 화면에 보이기 쉽지만 4xx 본문 형식이 바뀐다. 사용자는 헤더를 골랐다 |
| 순서를 `HIGHEST_PRECEDENCE + 1`로 | Boot의 문자 인코딩 필터도 가장 앞이라 둘 사이 순서가 정해지지 않았다. 동작 차이는 없다 |

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java b/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
index 8baee9b..469c78e 100644
--- a/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
@@ -5,9 +5,11 @@ import java.sql.SQLException;
 import java.util.ArrayList;
 import java.util.List;
 import java.util.Map;
+import java.util.Objects;
 import java.util.UUID;
 import org.slf4j.Logger;
 import org.slf4j.LoggerFactory;
+import org.slf4j.MDC;
 import org.springframework.context.MessageSourceResolvable;
 import org.springframework.dao.PessimisticLockingFailureException;
 import org.springframework.http.HttpHeaders;
@@ -108,9 +110,11 @@ class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
     }
 
     // 응답에는 고정 문구만 싣는다. 예외 메시지에 SQL·내부 값이 들어 있을 수 있다
-    // traceId 는 고객 문의 때 로그를 찾는 열쇠다. 지금은 오류마다 새로 만들고, 요청 전체를 잇는 추적 ID 는 레슨 10·24 에서 바꾼다
+    // traceId 는 보통 요청 필터(TraceIdFilter)가 만든 값이라 응답 헤더와 같다. MDC 에 없을 때만(필터를 거치지 않은 호출) 새로 만들고,
+    // 그때는 헤더와 다르다
     private static ResponseEntity<Object> unexpected(Exception e, HttpStatusCode statusCode, HttpHeaders headers) {
-        String traceId = UUID.randomUUID().toString();
+        String traceId = Objects.requireNonNullElseGet(
+                MDC.get(TraceIdFilter.MDC_KEY), () -> UUID.randomUUID().toString());
         log.error("unexpected error traceId={}", traceId, e);
         return json(statusCode, headers, ApiResponse.failure(ErrorCode.INTERNAL_ERROR, Map.of("traceId", traceId)));
     }
diff --git a/hyunsu/src/main/resources/application.yml b/hyunsu/src/main/resources/application.yml
index 10dbbf5..922c5cf 100644
--- a/hyunsu/src/main/resources/application.yml
+++ b/hyunsu/src/main/resources/application.yml
@@ -41,6 +41,11 @@ spring:
   config:
     import: optional:file:.env[.properties]
 
+logging:
+  pattern:
+    # 로그 줄마다 요청의 추적 ID(TraceIdFilter)를 찍는다. Spring Boot 기본 로그 형식의 상관 ID 자리에 들어간다
+    correlation: "[%X{traceId:-}] "
+
 pocketbank:
   transfer:
     # 계좌당 하루(한국 날짜 00:00~24:00)에 보낼 수 있는 이체 합계(원). 출금은 넣지 않는다(레슨 8 사용자 결정)
```

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `TraceIdFilterTest` (새) | 처리 중 MDC와 헤더가 같은 ID, 끝나면 MDC에서 지움 / 예외로 끝나도 지움 |
| `AccountControllerTest` | 성공·실패 응답 모두 요청마다 다른 `X-Trace-Id` / 요청 중 남긴 업무 오류 로그 줄에 그 요청의 ID |
| `AccountControllerErrorTest` | 500 응답의 헤더와 본문 `data.traceId`가 같다 |

## 검증

- **재현 → 수정:** 헤더 없음(테스트 3개 실패) → 필터 → 통과
- **변이:** 로그 형식(`correlation`)을 비우면 로그 테스트 실패 / `MDC.remove`를 지우면 필터 테스트 2개 실패 → 되돌림
- **`./gradlew check --rerun-tasks`:** 종료 코드 0, 테스트 449개 통과

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음 | — |
| SHOULD IMPROVE | `finally MDC.remove`를 지키는 테스트가 없다 | `TraceIdFilterTest` |
| SHOULD IMPROVE | "필터 밖(테스트 등)" 주석이 부정확(웹 슬라이스에도 필터가 붙는다) | "MDC에 없을 때만, 그때는 헤더와 다르다"로 |
| ALTERNATIVE | 요청 밖 로그(기동 로그)의 빈 `[] `는 Logback `%replace`로 없앨 수 있다 / 500 ERROR 로그 메시지의 `traceId=`가 줄 앞 패턴과 겹친다(패턴이 바뀌어도 메시지에 남아 둔다) / 위 표 | — |
| DEFER | 예외가 서블릿 밖으로 나가 `/error`로 가는 경로의 Tomcat 로그에는 ID가 없다(드묾) / 비동기를 들이면 `TaskDecorator`로 MDC 복사 / CORS를 들이면 `Access-Control-Expose-Headers: X-Trace-Id` / Tomcat이 거절한 요청(②-c)은 필터를 안 거쳐 헤더가 없다(범위 밖) | 이후 |
| KEEP | UUID v4, 클라이언트 ID 무시, 처리 전 헤더, 자기 키만 `remove` | — |

## 바뀐 파일

```
 M src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
 M src/main/resources/application.yml
 M src/test/java/com/pocketbank/channel/api/AccountControllerErrorTest.java
 M src/test/java/com/pocketbank/channel/api/AccountControllerTest.java
?? src/main/java/com/pocketbank/shared/TraceIdFilter.java
?? src/test/java/com/pocketbank/shared/TraceIdFilterTest.java
 M ROADMAP.md
 M docs/changes/10-validation-errors.md
?? docs/changes/10-validation-errors-5.md
```

## 남은 작업

③-b 거부 사유 로그(`BusinessException` 내부 사유, 요청 검증 위반의 필드·제약 이름) → ④ Sentry

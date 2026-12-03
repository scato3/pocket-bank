# 레슨 10 · 덜어내기 ⓑ Tomcat 오류 밸브 제거

- 범위: Tomcat이 스프링보다 먼저 거절한 요청(경로의 NUL·깨진 UTF-8)에도 JSON을 주던 밸브와 그 테스트 장치를 지운다. 이 요청은 기본 400 HTML로 둔다
- 상태: 커밋 전
- 사용자 결정: 외부 비판("정상 클라이언트는 평생 안 보내는 요청에 Tomcat 밸브를 상속했고, 테스트하려고 `org.apache.coyote` 패키지에 클래스까지 심었다")을 받아들여 덜어내기를 진행한다
- 계획 변경: ROADMAP의 레슨 10 ②-c를 철회로 고쳤다
- 파일:
  - 운영: `JsonErrorReportValve`·`TomcatErrorPageConfig`·`HttpErrorCodeMapper` 삭제, `GlobalExceptionHandler` 수정
  - 테스트: `CoyoteTestSupport`·`JsonErrorReportValveTest` 삭제, `AccountControllerTest` 두 건 삭제

---

## 지운 뒤 실제 응답

- `/api/accounts/100-%00/transactions`를 보내면 400 `text/html`이 오고, 본문은 `<h1>HTTP Status 400 – Bad Request</h1>`다. 서버 이름과 버전은 없다.
- 이유는 서브 에이전트가 Boot 소스에서 확인했다. Boot의 `TomcatWebServerFactoryCustomizer.customizeErrorReportValve`가 `server.error.include-stacktrace`가 기본값 `never`일 때 `showServerInfo(false)`와 `showReport(false)`를 건다.
- 함정: 이 설정을 `always`나 `on_param`으로 바꾸면 Tomcat 기본 페이지(서버 이름·버전 포함)가 다시 나간다. 지금 설정 파일에는 이 키가 없다.

## 파일별 변경

### 삭제

- `JsonErrorReportValve`, `TomcatErrorPageConfig`: Tomcat의 `ErrorReportValve`를 상속해 JSON 본문을 썼다. Tomcat을 올리면 깨질 수 있었다.
- `HttpErrorCodeMapper`: 밸브와 스프링 처리기가 같은 상태→코드 정책을 쓰려고 따로 뺀 클래스다. 밸브가 사라져 쓰는 곳이 하나라 처리기 안으로 옮겼다.

### `GlobalExceptionHandler`

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java b/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
index 964816c..050d71c 100644
--- a/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
@@ -165,7 +165,16 @@ class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
                 "request rejected status={} exception={}",
                 statusCode.value(),
                 ex.getClass().getSimpleName());
-        return json(statusCode, headers, ApiResponse.failure(HttpErrorCodeMapper.toErrorCode(statusCode)));
+        return json(statusCode, headers, ApiResponse.failure(codeOfStatus(statusCode)));
+    }
+
+    // 따로 코드를 정하지 않은 4xx(415·406 등)는 HTTP 상태는 그대로 두고 code 만 INVALID_REQUEST 로 묶는다
+    private static ErrorCode codeOfStatus(HttpStatusCode statusCode) {
+        return switch (statusCode.value()) {
+            case 404 -> ErrorCode.NOT_FOUND;
+            case 405 -> ErrorCode.METHOD_NOT_ALLOWED;
+            default -> ErrorCode.INVALID_REQUEST;
+        };
     }
 
     // 응답에는 고정 문구만 싣는다. 예외 메시지에 SQL·내부 값이 들어 있을 수 있다
```

- 5xx 분기는 옮기지 않았다. 이 메서드를 부르는 바로 앞에서 5xx를 모두 `unexpected()`로 보내, 들어오는 값은 4xx뿐이다(서브 에이전트가 모든 경로를 따라가 확인했다).

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `CoyoteTestSupport`(`org.apache.coyote` 패키지) | 삭제 |
| `JsonErrorReportValveTest` | 삭제 |
| `AccountControllerTest` | "Tomcat이 막는 잘못된 경로도 400 JSON", "Tomcat 오류와 스프링 오류의 응답 구조가 같다" 두 건 삭제 |

## 검증

- **재현:** 지우는 변경이다. 지운 뒤 실제 요청으로 응답(400 HTML, 서버 정보 없음)을 확인했다.
- **`./gradlew check`:** 종료 코드 0. `test` 478개 통과
- **서브 에이전트 검증:**

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음. 지운 클래스를 가리키는 참조는 src·빌드·CLAUDE.md에 0건 | — |
| SHOULD IMPROVE | ROADMAP 레슨 10 ②-c가 사실과 맞지 않는다 | 철회로 고쳤다 |
| ALTERNATIVE | `%00` 요청이 400이고 서버 정보가 없는지 보는 회귀 테스트(위 `include-stacktrace` 함정을 잡는다) | 넣지 않는다. 이것도 Tomcat 동작에 기대는 테스트다 |
| DEFER | 게이트웨이·리버스 프록시가 생기면 비정상 경로를 거기서 막는다 | 확인 안 함 |
| KEEP | 처리기 안으로 옮긴 `codeOfStatus`. 더 지울 것과 새로 더한 불필요한 코드는 없다 | — |

## 바뀐 파일

```
 M ROADMAP.md
 M src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
 D src/main/java/com/pocketbank/shared/HttpErrorCodeMapper.java
 D src/main/java/com/pocketbank/shared/JsonErrorReportValve.java
 D src/main/java/com/pocketbank/shared/TomcatErrorPageConfig.java
 M src/test/java/com/pocketbank/channel/api/AccountControllerTest.java
 D src/test/java/com/pocketbank/shared/JsonErrorReportValveTest.java
 D src/test/java/org/apache/coyote/CoyoteTestSupport.java
?? docs/changes/10-review-fixes-7.md
```

## 남은 작업

- ⓒ `RejectReason`·`ValidationCode` 단순화
- ⓓ 과한 방어 줄이기: Sentry 설정 실수 대비, 커서 키 지우기, 커서 정규형 검사, 이름 검증

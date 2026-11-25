# 레슨 2 · ⑤-a 채널계 HTTP API `POST /api/accounts`

- 목표: 고객이 HTTP로 계좌를 개설한다. 채널계 컨트롤러가 요청을 검증하고 계정계 정문(`AccountApi`)에 맡긴다
- 검증: `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 35개 통과
- 상태: 커밋 전. 서브 에이전트 검증에서 500이 나는 입력이 확인되어 다음 묶음(⑤-b, ⑤-c)에서 고친다

---

## 1. `src/main/java/com/pocketbank/channel/api/AccountController.java` (새 파일)

```diff
+++ b/src/main/java/com/pocketbank/channel/api/AccountController.java
@@ -0,0 +1,45 @@
+package com.pocketbank.channel.api;
+
+import com.pocketbank.account.AccountApi;
+import com.pocketbank.account.AccountResult;
+import com.pocketbank.account.AccountStatus;
+import jakarta.validation.Valid;
+import jakarta.validation.constraints.NotBlank;
+import jakarta.validation.constraints.Size;
+import java.math.BigDecimal;
+import java.time.Instant;
+import org.springframework.http.HttpStatus;
+import org.springframework.web.bind.annotation.PostMapping;
+import org.springframework.web.bind.annotation.RequestBody;
+import org.springframework.web.bind.annotation.RequestMapping;
+import org.springframework.web.bind.annotation.ResponseStatus;
+import org.springframework.web.bind.annotation.RestController;
+
+@RestController
+@RequestMapping("/api/accounts")
+class AccountController {
+
+    private final AccountApi accountApi;
+
+    AccountController(AccountApi accountApi) {
+        this.accountApi = accountApi;
+    }
+
+    @PostMapping
+    @ResponseStatus(HttpStatus.CREATED)
+    AccountResponse open(@Valid @RequestBody OpenAccountRequest request) {
+        return AccountResponse.from(accountApi.open(request.ownerName()));
+    }
+
+    record OpenAccountRequest(@NotBlank @Size(max = 50) String ownerName) {}
+
+    // 계정계 결과를 그대로 내보내지 않고 API 전용 형식으로 옮긴다. 계정계 결과가 바뀌어도 API 응답은 따로 관리한다
+    record AccountResponse(
+            String accountNumber, String ownerName, BigDecimal balance, AccountStatus status, Instant openedAt) {
+
+        static AccountResponse from(AccountResult result) {
+            return new AccountResponse(
+                    result.accountNumber(), result.ownerName(), result.balance(), result.status(), result.openedAt());
+        }
+    }
+}
```

**왜:**
- 요청·응답 record를 컨트롤러 안에 두었다. 이 API에서만 쓰는 형식이고, 묶음당 코드 파일 수를 지키려고
- 응답은 계정계 결과(`AccountResult`)를 그대로 내보내지 않고 API 전용 record로 옮긴다. 계정계 결과가 바뀌어도 API 응답은 따로 관리한다
- 채널계 서비스 없이 컨트롤러가 정문을 바로 부른다. 채널계에 할 일(멱등키)이 생기는 9번에서 서비스를 만든다

---

## 테스트 변경 (코드는 생략)

| 파일 | 바꾼 것 | 왜 |
|---|---|---|
| `AccountControllerTest.java` (새 파일) | 앱을 실제 포트로 띄워 정상 개설(201, 응답 필드, 내부 id 없음, UTC 시각), 빈 이름·51자·이름 없음·전각 공백만 있는 이름(400 `ProblemDetail`) 확인. 끝나면 커밋된 계좌 삭제 | HTTP부터 DB까지 한 번에 확인. `HealthControllerTest`와 설정이 같아 컨텍스트를 함께 쓴다 |

## 재현 기록

- 가정: `@NotBlank`가 `trim()`으로 검사해 전각 공백만 있는 이름을 통과시키고, 엔티티 예외가 500이 될 것
- 실제: 400 `"Invalid request content."`. Hibernate Validator 9.1.5의 `@NotBlank`는 `String.isBlank()`로 검사해 전각 공백도 빈 값으로 본다(서브 에이전트가 바이트코드로 확인). **가정이 틀려서 예외 처리를 추가하지 않았다.** 테스트는 동작 보장용으로 남겼다

## 서브 에이전트 검증 — 찾은 빈틈 (다음 묶음에서 처리)

| 입력 | 결과 | 원인 |
|---|---|---|
| `"홍\u0000길동"` (NUL) | **500**, 기본 에러 형식 | 검증·엔티티를 통과하고 PostgreSQL이 저장을 거부(`invalid byte sequence for encoding "UTF8": 0x00`) |
| NBSP·폭 없는 공백만 있는 이름 | 201 저장 | `isBlank()`가 이 문자들을 공백으로 보지 않는다 |
| 제어 문자(`\u0007`), 짝 없는 서로게이트(`\uD800`) | 201 저장 | 검사 규칙이 없다 |
| `{"ownerName": 123}` | 201, `"123"`으로 저장 | Jackson의 스칼라 강제 변환 기본값 |
| 앞뒤 공백 포함 51자, 이모지 26개 | 400 | 요청 검증(`@Size`, UTF-16 길이)이 엔티티(공백 제거 후 글자 수)보다 엄격. 500은 아니다 |

확인했고 문제없던 것: body 없음·JSON 아님·배열·`null`은 400, `text/plain`은 415, 500만 자 문자열은 400, 모르는 필드(`balance`)는 무시되고 잔액 0으로 개설, 중첩 record의 Jackson 3 직렬화, 모듈 경계

## 바뀐 파일

```
?? src/main/java/com/pocketbank/channel/api/AccountController.java
?? src/test/java/com/pocketbank/channel/api/AccountControllerTest.java
?? docs/changes/02-account-open-5a.md
```

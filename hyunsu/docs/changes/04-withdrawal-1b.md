# 레슨 4 · ①-b 성공 응답 감싸기

- 범위: 계좌 개설·입금의 성공 응답을 `ApiResponse.success()`로 감싼다. HTTP 상태(201·200)와 `AccountResponse` 필드는 그대로이고, 위치만 `data` 아래로 옮긴다
- 상태: 커밋 전 (①-a와 함께 작업 트리에 있다)
- 계획 변경: ROADMAP의 ①-b(감싸기 + `BusinessException` + 없는 계좌 404)를 나눴다. 묶음당 코드 파일을 3개 이하로 맞추기 위해서다. 업무 오류는 ①-c, 임시 처리기 제거는 ①-d로 옮겼다. `HealthController` 감싸기는 ①-b2로 새로 넣었다(서브 에이전트 지적)

```json
// 이전
{ "accountNumber": "100-0000000001", "ownerName": "홍길동", "balance": 1234, ... }
// 이후
{ "code": "SUCCESS", "message": "success", "data": { "accountNumber": "100-0000000001", "ownerName": "홍길동", "balance": 1234, ... } }
```

---

## 1. `src/main/java/com/pocketbank/channel/api/AccountController.java`

```diff
@@ -3,6 +3,7 @@ package com.pocketbank.channel.api;
 import com.pocketbank.account.AccountApi;
 import com.pocketbank.account.AccountResult;
 import com.pocketbank.account.AccountStatus;
+import com.pocketbank.shared.ApiResponse;
 import jakarta.validation.Valid;
 import jakarta.validation.constraints.NotBlank;
 import jakarta.validation.constraints.NotNull;
@@ -36,14 +37,15 @@ class AccountController {
 
     @PostMapping
     @ResponseStatus(HttpStatus.CREATED)
-    AccountResponse open(@Valid @RequestBody OpenAccountRequest request) {
-        return AccountResponse.from(accountApi.open(request.ownerName()));
+    ApiResponse<AccountResponse> open(@Valid @RequestBody OpenAccountRequest request) {
+        return ApiResponse.success(AccountResponse.from(accountApi.open(request.ownerName())));
     }
 
     // 멱등키가 없어 같은 요청을 다시 보내면 두 번 입금된다. 레슨 9 에서 막는다
     @PostMapping("/{accountNumber}/deposits")
-    AccountResponse deposit(@PathVariable String accountNumber, @Valid @RequestBody DepositRequest request) {
-        return AccountResponse.from(accountApi.deposit(accountNumber, request.amount()));
+    ApiResponse<AccountResponse> deposit(
+            @PathVariable String accountNumber, @Valid @RequestBody DepositRequest request) {
+        return ApiResponse.success(AccountResponse.from(accountApi.deposit(accountNumber, request.amount())));
     }
 
     // 계정계 엔티티가 거부한 입력(숨은 문자 등)을 500 대신 400 으로 돌려준다
```

- 컨트롤러는 계정계 결과를 API 형식(`AccountResponse`)으로 옮기고, 그것을 봉투에 넣는다. 봉투를 씌우는 위치를 컨트롤러로 둔 이유는 응답 모양이 HTTP API의 관심사이기 때문이다. 계정계(`AccountApi`)는 HTTP를 모른다
- `ResponseBodyAdvice`로 모든 응답을 자동으로 감싸는 방법도 있다. 쓰지 않았다. 반환 타입이 실제 응답 모양과 달라져 코드만 보고 응답을 알 수 없고, 오류 응답이나 이미 감싼 응답을 다시 감싸지 않도록 예외 처리가 필요하다

## 2. `src/main/java/com/pocketbank/channel/package-info.java`

```diff
@@ -8,7 +8,7 @@
  */
 @ApplicationModule(
         displayName = "채널계 (channel)",
-        allowedDependencies = {"account", "external"})
+        allowedDependencies = {"account", "external", "shared"})
 package com.pocketbank.channel;
 
 import org.springframework.modulith.ApplicationModule;
```

- 채널계는 허용 목록에 적힌 모듈만 쓸 수 있다. `"shared"`를 빼면 `ModularityTest`가 실패한다(직접 확인)

---

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `AccountControllerTest` | 개설 테스트: `$.code`가 `SUCCESS`이고, 계좌 정보는 `$.data.*`에서 확인. 내부 `id`가 없다는 확인도 `$.data.id`로 |
| `AccountControllerTest` | 입금 테스트: `$.code`가 `SUCCESS`, `$.data.balance`가 1234 |
| `AccountControllerTest` | 계좌 개설 헬퍼 `openAccount`: `$.data.accountNumber`에서 계좌번호를 꺼냄(개설 테스트와 같은 `jsonPath` 방식) |

## 검증

- 재현: 테스트를 먼저 고치고 돌리자 `AccountControllerTest` 9개 실패(성공 응답 검사 2개 + 헬퍼를 쓰는 7개)
- 수정 후: `AccountControllerTest` 통과
- 모듈 의존: `"shared"`를 빼고 돌리면 `ModularityTest` 실패, 넣으면 통과
- `./gradlew check --rerun-tasks`: 종료 코드 0, 테스트 113개 통과(실패·에러 0). 검증 중 한 번은 서브 에이전트와 같은 build 폴더에서 동시에 돌아 결과 파일 오류로 종료 코드 1이 났다. 테스트 실패는 아니었고, 단독으로 다시 돌려 0을 확인했다

### 서브 에이전트 검증

| 구분 | 지적 | 처리 |
|---|---|---|
| must-fix | 없음 | — |
| should | 묶음 보고서가 없고, `04-withdrawal-1a.md`·`04-withdrawal.md`의 ①-b 범위가 실제와 다름 | 이 문서 작성, 두 문서의 범위 수정 |
| should | `HealthController`도 감싸야 한다. 결정 5번이 "성공·실패 모두"이고 `/api/health`의 실패 응답은 이미 봉투다 | 동의. 코드 파일 수 때문에 ①-b2로 미룸(ROADMAP에 추가) |
| should | `openAccount`의 `instanceof` 삼항식이 읽기 어렵고, `accountNumber`가 없으면 NPE가 난다 | `jsonPath` 방식으로 바꿈 |
| nit | `package-info`에 추가한 설명 줄이 `allowedDependencies`를 말로 다시 적은 것 | 지움 |
| nit | 헬퍼가 `$.code`를 확인하지 않음 | 개설 테스트가 확인하므로 그대로 둠 |

## 바뀐 파일

- `src/main/java/com/pocketbank/channel/api/AccountController.java`
- `src/main/java/com/pocketbank/channel/package-info.java`
- `src/test/java/com/pocketbank/channel/api/AccountControllerTest.java`
- `ROADMAP.md`, `docs/changes/04-withdrawal.md`, `docs/changes/04-withdrawal-1a.md`(남은 작업의 묶음 번호)

## 남은 작업

- ①-b2: `HealthController` 응답 감싸기
- ①-c: `BusinessException` + `ErrorCode.ACCOUNT_NOT_FOUND`, 없는 계좌 입금은 404
- ①-d: 엔티티의 입력 거부를 업무 오류로 바꾸고, `AccountController`의 임시 `IllegalArgumentException` 처리기를 지운다

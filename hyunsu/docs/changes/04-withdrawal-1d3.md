# 레슨 4 · ①-d3 임시 처리기 제거 (서버 버그는 500 + traceId)

- 범위: `AccountController`의 임시 `@ExceptionHandler(IllegalArgumentException.class)`를 지운다. 서버 쪽 코드 버그로 난 `IllegalArgumentException`은 전역 처리기의 `Exception` 처리기로 가서 500 + `data.traceId` + ERROR 로그가 된다
- 상태: 커밋 전
- 코드 파일 3개: 운영 `AccountController`, 테스트 `AccountControllerErrorTest`(새 파일)·`GlobalExceptionHandlerTest`
- 고객 입력 때문에 `IllegalArgumentException`이 나는 곳은 남지 않았다. 남은 것은 `AccountNumber.format`(시퀀스 범위), `AccountEntity.open`의 계좌번호·개설 시각, `JournalEntryEntity` 불변식, `BusinessException` 생성자(5xx 코드 오용)로 모두 서버가 만든 값의 검사다

```json
// 전: 서버 버그(예: 계좌번호 시퀀스가 자릿수 초과)도 HTTP 400, WARN 로그
{ "detail": "Invalid account request.", "instance": "/api/accounts/100-.../deposits", ... }
// 후: HTTP 500, ERROR 로그(스택 포함)
{ "code": "INTERNAL_ERROR", "message": "일시적인 오류가 발생했습니다", "data": { "traceId": "..." } }
```

---

## 운영 코드

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java b/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
--- a/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
+++ b/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
@@ -11,11 +11,7 @@ import jakarta.validation.constraints.Positive;
 import jakarta.validation.constraints.Size;
 import java.math.BigDecimal;
 import java.time.Instant;
-import org.slf4j.Logger;
-import org.slf4j.LoggerFactory;
 import org.springframework.http.HttpStatus;
-import org.springframework.http.ProblemDetail;
-import org.springframework.web.bind.annotation.ExceptionHandler;
 import org.springframework.web.bind.annotation.PathVariable;
 import org.springframework.web.bind.annotation.PostMapping;
 import org.springframework.web.bind.annotation.RequestBody;
@@ -27,8 +23,6 @@ import org.springframework.web.bind.annotation.RestController;
 @RequestMapping("/api/accounts")
 class AccountController {
 
-    private static final Logger log = LoggerFactory.getLogger(AccountController.class);
-
     private final AccountApi accountApi;
 
     AccountController(AccountApi accountApi) {
@@ -48,14 +42,6 @@ class AccountController {
         return ApiResponse.success(AccountResponse.from(accountApi.deposit(accountNumber, request.amount())));
     }
 
-    // 임시 처리(레슨 4 ①-d3 에서 지운다). 고객 입력 거부는 이제 BusinessException 이라 여기로 오지 않는다
-    // 남은 건 서버 쪽 코드 버그(계좌번호 생성, 원장 불변식 등)뿐인데 400 으로 보인다. 그래서 로그를 남긴다
-    @ExceptionHandler(IllegalArgumentException.class)
-    ProblemDetail handleInvalidInput(IllegalArgumentException e) {
-        log.warn("account request rejected: {}", e.getMessage());
-        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Invalid account request.");
-    }
-
     record OpenAccountRequest(@NotBlank @Size(max = 50) String ownerName) {}
 
     // 소수·최댓값은 계정계 엔티티 규칙이 거부한다(INVALID_AMOUNT). 여기서 같은 규칙을 다시 쓰지 않는다
```

- 처리기와 그것만 쓰던 `Logger`·`ProblemDetail`·`ExceptionHandler` import를 지웠다
- 컨트롤러 안의 처리기는 전역 처리기보다 먼저 선택된다. 남겨 두면 이 컨트롤러에서 난 서버 버그만 400으로 바뀌어 장애 알림에서 빠진다

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `AccountControllerErrorTest` (새 파일) | `@WebMvcTest(AccountController.class)` + `@MockitoBean AccountApi`. 개설 중 정문이 실제로 일어날 수 있는 버그(`account sequence out of range`)를 던지면 500 `INTERNAL_ERROR`, `data.traceId` 있음, 예외 메시지·내부 값이 응답에 없음을 확인 |
| `GlobalExceptionHandlerTest` | 업무 오류 예시를 `NOT_FOUND`(없는 API)에서 실제 업무 코드 `ACCOUNT_NOT_FOUND`로. 동작 변화 없음 |

## 검증

- 재현: 새 테스트가 실패(`expected: 500 but was: 400`)
- 수정 후: `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 118개 통과(실패·에러 0). 서브 에이전트 반영 뒤 다시 실행해도 같다
- `src`에서 "임시 처리", "Invalid account request", `handleInvalidInput` 검색 결과 없음

### 서브 에이전트 검증

| 구분 | 지적 | 처리 |
|---|---|---|
| must-fix | 없음. 개설·입금의 고객 입력(이름·금액·극단적 지수·긴 경로 변수)은 모두 `BusinessException`이나 요청 검증 400으로 끝나고, 남은 IAE는 서버가 만든 값에만 걸린다 | — |
| should | 테스트 예시(계좌 시퀀스 초과)는 개설에서만 나는데 입금에서 던지게 했다 | 개설(`POST /api/accounts`)로 바꿈 |
| should | 레슨 문서 2-7의 "지금은 과도기" 문장이 처리기가 아직 있는 것처럼 읽힌다 | 과거형으로, 2-9 참조 |
| should | 경로 변수 계좌번호에 NUL·깨진 UTF-8이 오면 DB 인코딩 오류로 500일 수 있다(Tomcat이 먼저 막는지는 확인 안 함). 이번 변경과 무관하게 전에도 500 | 계좌번호 형식 검증은 레슨 10(입력 검증)에서 |
| nit | 응답에 내부 값(`10000000000`)이 없는지도 보면 의도가 분명하다 | 추가 |
| nit | ERROR 로그가 남는지는 테스트하지 않는다 | 그대로. 기존 전역 처리기 테스트도 로그는 보지 않는다. Sentry를 붙이는 레슨 10에서 |
| nit | ROADMAP 레슨 4 "정리할 것" 줄에 완료 표시가 없다 | "(①-d1~①-d3 완료)" 추가 |

## 바뀐 파일

- `src/main/java/com/pocketbank/channel/api/AccountController.java`
- `src/test/java/com/pocketbank/channel/api/AccountControllerErrorTest.java` (새 파일)
- `src/test/java/com/pocketbank/shared/GlobalExceptionHandlerTest.java`
- `ROADMAP.md`, `docs/changes/04-withdrawal.md`, 이 문서

## 남은 작업

- ② 출금 규칙과 전표: `AccountEntity.withdraw` + 출금 전표 + `entry_type` CHECK에 `WITHDRAWAL` 추가(새 마이그레이션)
- ③ 출금 서비스·정문·API, 잔액 부족은 422 `INSUFFICIENT_BALANCE`
- 레슨 10: 금액 오류 `code` 매핑 통일, 거부 사유 로그, 경로 변수 계좌번호 형식 검증, ERROR 로그 테스트

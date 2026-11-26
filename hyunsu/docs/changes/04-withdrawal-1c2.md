# 레슨 4 · ①-c2 없는 계좌는 404 ACCOUNT_NOT_FOUND

- 범위: 없는 계좌에 입금하면 `IllegalArgumentException`(임시 처리기가 400) 대신 `BusinessException(ACCOUNT_NOT_FOUND)`로 404를 준다
- 상태: 커밋 전
- 코드 파일이 4개라 묶음 기준(2~3개)을 하나 넘었다. 운영 코드는 `ErrorCode` 한 줄과 `AccountService` 한 줄이다. 400 → 404로 동작이 바뀌어 서비스 테스트와 API 테스트를 같이 고치지 않으면 `check`가 깨진다. `ErrorCode` 상수만 먼저 넣는 묶음은 아무도 쓰지 않는 상수라 의미가 없다

```json
// 전: HTTP 400 (컨트롤러 임시 처리기, ProblemDetail)
{ "detail": "Invalid account request.", "instance": "/api/accounts/100-9999999999/deposits", ... }
// 후: HTTP 404
{ "code": "ACCOUNT_NOT_FOUND", "message": "계좌를 찾을 수 없습니다", "data": null }
```

---

## 1. `src/main/java/com/pocketbank/shared/ErrorCode.java` · `src/main/java/com/pocketbank/account/domain/AccountService.java`

```diff
diff --git a/src/main/java/com/pocketbank/account/domain/AccountService.java b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
@@ -1,6 +1,8 @@
 package com.pocketbank.account.domain;
 
 import com.pocketbank.account.AccountResult;
+import com.pocketbank.shared.BusinessException;
+import com.pocketbank.shared.ErrorCode;
 import java.math.BigDecimal;
 import java.time.Clock;
 import java.time.Instant;
@@ -42,7 +44,7 @@ public class AccountService {
     public AccountResult deposit(String accountNumber, BigDecimal amount) {
         AccountEntity account = accountRepository
                 .findByAccountNumber(accountNumber)
-                .orElseThrow(() -> new IllegalArgumentException("account not found"));
+                .orElseThrow(() -> new BusinessException(ErrorCode.ACCOUNT_NOT_FOUND));
         BigDecimal won = account.deposit(amount);
         journalEntryRepository.save(JournalEntryEntity.deposit(account.getId(), won, Instant.now(clock)));
         return toResult(account);
diff --git a/src/main/java/com/pocketbank/shared/ErrorCode.java b/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
--- a/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
@@ -7,6 +7,7 @@ public enum ErrorCode {
     INVALID_REQUEST(HttpStatus.BAD_REQUEST, "요청 형식이 올바르지 않습니다"),
     NOT_FOUND(HttpStatus.NOT_FOUND, "요청한 API 가 없습니다"),
     METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "지원하지 않는 요청 방식입니다"),
+    ACCOUNT_NOT_FOUND(HttpStatus.NOT_FOUND, "계좌를 찾을 수 없습니다"),
     INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "일시적인 오류가 발생했습니다");
 
     private final HttpStatus status;
```

- 금액이 소수인 경우(400)와 계좌가 없는 경우를 프론트가 `code`로 구분할 수 있다. 화면은 "계좌번호를 다시 확인해 주세요"처럼 따로 안내한다
- 컨트롤러의 임시 `IllegalArgumentException` 처리기를 더는 거치지 않는다. 그 처리기가 쓰던 `ProblemDetail`의 `instance`에 계좌번호가 실리던 경로 하나가 사라졌다
- 계정계가 `shared`에 의존하게 됐다. 계정계는 허용 목록(`allowedDependencies`)이 없어 `ModularityTest`가 그대로 통과한다. 계정계의 원칙("channel · external에 의존하지 않는다")과도 충돌하지 않는다
- 404로 계좌가 있는지 알려 주는 건 숨기지 않았다. 은행도 이체 전 수취인 조회로 알려 주는 정보다. 열거 공격은 인증·호출 횟수 제한·마스킹으로 막는다(레슨 22·23)

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `AccountServiceTest` | 없는 계좌 입금이 `BusinessException`이고 `errorCode`가 `ACCOUNT_NOT_FOUND`인지 확인(전: `IllegalArgumentException`). 원장을 쓰지 않는다는 확인은 그대로 |
| `AccountControllerTest` | 없는 계좌 입금이 404, `$.code`가 `ACCOUNT_NOT_FOUND`, `$.data`가 `null`이고 응답에 계좌번호가 없는지 확인(전: 400 `ProblemDetail`) |
| `AccountControllerTest` | 임시 처리기 헬퍼 주석의 묶음 번호를 ①-c → ①-d로 |

## 검증

- 재현: `ErrorCode`에 값만 추가하고 테스트를 돌리자 2개 실패
  - `AccountServiceTest`: `Expecting actual throwable to be an instance of: BusinessException but was: IllegalArgumentException: account not found`
  - `AccountControllerTest`: `Status expected:<404 NOT_FOUND> but was:<400 BAD_REQUEST>`
- 수정 후: `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 115개 통과(실패·에러 0)

### 서브 에이전트 검증

| 구분 | 지적 | 처리 |
|---|---|---|
| must-fix | 묶음 보고서가 없다 | 이 문서 작성 |
| should | ROADMAP·레슨 문서의 진행 상태가 낡았다(①-c2 ⬜, ①-c1 "커밋 전", "없는 계좌는 지금 400") | 고침 |
| should | ROADMAP의 `shared` 설명이 "지금은 `Clock` 하나"로 남아 있다 | 지금 들어 있는 것으로 고침 |
| should | 계정계에 `allowedDependencies`가 없어 `shared` 외 의존을 Modulith가 막지 않는다 | 이번 범위 밖. ROADMAP "미뤄 둔 것"에 적음 |
| should | 404의 계좌 열거 위험 판단과, 입금 응답에 예금주 이름·잔액이 실리는 더 큰 노출 | 코드 변경 없음. 레슨 문서(Q9)와 ROADMAP "미뤄 둔 것"에 적음 |
| nit | 테스트 헬퍼 주석이 ①-c를 가리킨다 | ①-d로 |
| nit | `jsonPath("$.data").isEmpty()`는 `null`뿐 아니라 `{}`·`""`도 통과한다 | 본문을 받아 `JsonPath.read(...)`가 `null`인지 확인 |
| nit | 응답에 계좌번호가 없는지 확인하지 않는다 | `doesNotContain("100-9999999999")` 추가 |
| nit | `GlobalExceptionHandlerTest`가 업무 오류 예시로 `NOT_FOUND`를 쓴다 | 바꾸면 코드 파일이 5개라 ①-d로 미룸(ROADMAP에 적음) |
| nit | `ErrorCode`가 `HttpStatus`를 품어 "서비스는 HTTP를 모른다"는 정확하지 않다 | 레슨 문서 표현을 고침 |

## 바뀐 파일

- `src/main/java/com/pocketbank/shared/ErrorCode.java`
- `src/main/java/com/pocketbank/account/domain/AccountService.java`
- `src/test/java/com/pocketbank/account/domain/AccountServiceTest.java`
- `src/test/java/com/pocketbank/channel/api/AccountControllerTest.java`
- `ROADMAP.md`, `docs/changes/04-withdrawal.md`

## 남은 작업

- ①-d: 엔티티의 입력 거부(숨은 문자, 소수·최댓값 초과 금액)를 업무 오류로 바꾸고, `AccountController`의 임시 `IllegalArgumentException` 처리기를 지운다. `GlobalExceptionHandlerTest`의 업무 오류 예시를 `ACCOUNT_NOT_FOUND`로 바꾼다

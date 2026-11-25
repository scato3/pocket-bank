# 레슨 3 · ④-b 채널계 HTTP 입금 API

- 범위: `POST /api/accounts/{accountNumber}/deposits`, 컨트롤러 테스트 정리 방식 변경, 테스트 공용 정리 헬퍼 `CommittedAccounts`. 레슨 3 완료
- 검증: `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 80개 통과

---

## 1. `src/main/java/com/pocketbank/channel/api/AccountController.java`

```diff
@@ -5,6 +5,8 @@ import com.pocketbank.account.AccountResult;
 import com.pocketbank.account.AccountStatus;
 import jakarta.validation.Valid;
 import jakarta.validation.constraints.NotBlank;
+import jakarta.validation.constraints.NotNull;
+import jakarta.validation.constraints.Positive;
 import jakarta.validation.constraints.Size;
 import java.math.BigDecimal;
 import java.time.Instant;
@@ -13,6 +15,7 @@ import org.slf4j.LoggerFactory;
 import org.springframework.http.HttpStatus;
 import org.springframework.http.ProblemDetail;
 import org.springframework.web.bind.annotation.ExceptionHandler;
+import org.springframework.web.bind.annotation.PathVariable;
 import org.springframework.web.bind.annotation.PostMapping;
 import org.springframework.web.bind.annotation.RequestBody;
 import org.springframework.web.bind.annotation.RequestMapping;
@@ -37,18 +40,27 @@ class AccountController {
         return AccountResponse.from(accountApi.open(request.ownerName()));
     }
 
+    // 멱등키가 없어 같은 요청을 다시 보내면 두 번 입금된다. 레슨 9 에서 막는다
+    @PostMapping("/{accountNumber}/deposits")
+    AccountResponse deposit(@PathVariable String accountNumber, @Valid @RequestBody DepositRequest request) {
+        return AccountResponse.from(accountApi.deposit(accountNumber, request.amount()));
+    }
+
     // 계정계 엔티티가 거부한 입력(숨은 문자 등)을 500 대신 400 으로 돌려준다
     // 임시 처리(레슨 4 에서 업무 오류 전용 예외로 바꾼다). 한계: 코드 버그로 나는 IllegalArgumentException
     // (예: 시퀀스 상한과 MAX_SEQUENCE 불일치)도 400 으로 보인다. 그래서 응답과 별개로 로그를 남긴다
     // 예외 메시지에는 입력값이 들어가지 않는다. 응답에는 고정 문구만 쓴다
     @ExceptionHandler(IllegalArgumentException.class)
     ProblemDetail handleInvalidInput(IllegalArgumentException e) {
-        log.warn("account open rejected: {}", e.getMessage());
+        log.warn("account request rejected: {}", e.getMessage());
         return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Invalid account request.");
     }
 
     record OpenAccountRequest(@NotBlank @Size(max = 50) String ownerName) {}
 
+    // 소수·최댓값은 계정계 엔티티 규칙이 거부한다(위 처리기가 400 으로). 여기서 같은 규칙을 다시 쓰지 않는다
+    record DepositRequest(@NotNull @Positive BigDecimal amount) {}
+
     // 계정계 결과를 그대로 내보내지 않고 API 전용 형식으로 옮긴다. 계정계 결과가 바뀌어도 API 응답은 따로 관리한다
     record AccountResponse(
             String accountNumber, String ownerName, BigDecimal balance, AccountStatus status, Instant openedAt) {
```

- 응답은 200과 바뀐 계좌 정보다. 새 자원(거래)의 id를 아직 주지 않아 201·`Location`은 쓰지 않는다
- 요청 검증은 `@NotNull`, `@Positive`만 둔다. 소수·최댓값은 엔티티 규칙 한 곳에 두고, 그 거부가 400으로 나가는지는 테스트로 지킨다
- 임시 처리기의 로그 문구를 개설 전용("account open rejected")에서 "account request rejected"로 바꿨다. 입금 거부도 같은 처리기로 온다. 예외 메시지에는 계좌번호·금액이 들어가지 않는다
- 멱등키가 없다는 한계를 코드 주석에 남겼다(레슨 9)

## 2. `ROADMAP.md`, `docs/changes/03-deposit.md`

- ROADMAP: 레슨 3 ✅, 현재 위치 갱신, 남은 정리(헬퍼 통합) 추가. 레슨 4에 "없는 계좌 404", "오류 응답 `instance`의 계좌번호", 레슨 10에 "`{"amount": "1000"}`도 입금됨" 추가
- 레슨 정리 문서: 한눈에 보기, 2-7, 재현 → 수정, 면접 Q18·Q19

---

## 테스트 변경 (코드는 생략)

| 파일 | 바꾼 것 | 왜 |
|---|---|---|
| `CommittedAccounts.java` (새 파일) | 계좌번호로 커밋된 계좌를 원장 줄 → 전표 → 계좌 순서로, 트랜잭션 안에서 지우는 공용 헬퍼 | 세 번째 사용처가 생겨 공용으로 뺐다. 나머지 두 테스트는 다음 묶음에서 옮긴다 |
| `AccountControllerTest.java` | 정리를 `100-%` 전체 삭제에서 "이 테스트가 만든 계좌만"으로 | 입금 테스트가 원장을 커밋해 계좌만 지우면 외래 키 위반. 전체 삭제는 다른 클래스의 데이터도 건드린다 |
| `AccountControllerTest.java` | 1234원 입금 → 200, 응답 잔액 1234, DB 잔액 1234 | 정상 흐름과 커밋 |
| `AccountControllerTest.java` | `{}`, null, 0, -1000 → 400, detail `Invalid request content.` | 요청 검증 경로 |
| `AccountControllerTest.java` | 100.5, 10^19, `1E+2147483647` → 400, detail `Invalid account request.`, 잔액 0 그대로 | 엔티티 규칙 경로. 처리기가 없으면 500 |
| `AccountControllerTest.java` | 없는 계좌 → 400 | 지금 동작을 고정. 레슨 4에서 404로 |

## 재현 → 통과

- 테스트 먼저 작성: 새 테스트 9개가 `Status expected:<200|400> but was:<404 NOT_FOUND>` → 엔드포인트 추가 후 통과
- 거부 경로 확인: 로그에 100.5 → `amount must be a whole number of won`, 10^19·`1E+2147483647` → `amount must be at most ...`, 없는 계좌 → `account not found`. 이후 detail 문구 단언으로 고정
- 뮤테이션: `@Positive` 제거 → 0·-1000 케이스 실패. 되돌림
- 개인정보 확인: 400 응답의 `instance`를 출력해 보니 `/api/accounts/100-0000000004/deposits`처럼 계좌번호가 든 경로가 실렸다. 임시 출력은 지움

## 서브 에이전트 검증

`1e-1000000000`(바로 소수로 거부), 1000자 넘는 숫자(Jackson 길이 제한으로 400), 큰 지수 금액은 500이나 지연 없이 처리된다고 판단됐다(코드 추론). `CommittedAccounts`의 삭제 순서와 주석은 정확하다고 확인됐다. must-fix는 없었다.

| # | 지적 | 반영 |
|---|---|---|
| 1 | 400 응답 `instance`에 계좌번호가 든 경로가 나갈 것(money-no-sensitive-log) | 출력해서 확인함. Spring이 채우는 값이라 요청 검증 오류에도 나온다. 레슨 4 전역 처리기에서 막도록 ROADMAP에 기록 |
| 2 | nit: 문자열 `"1000"`도 Jackson 강제 변환으로 입금된다 | 레슨 10(강제 변환 끄기)에 기록 |
| 3 | nit: 거부 케이스에서 원장 0건은 보지 않는다 | 변경 없음. 원장 미기록은 `AccountServiceTest`가 확인 |
| 4 | nit: 400을 기대하는 개설 테스트가 회귀해 201이 나면 그 계좌는 추적 목록에 없어 남는다 | 변경 없음. 그때는 테스트가 실패해서 드러난다 |
| 5 | `AccountApiTest.deleteCommitted`가 헬퍼의 사본 | 다음 묶음에서 옮김 |

## 바뀐 파일

```
 M ROADMAP.md
 M docs/changes/03-deposit.md
 M src/main/java/com/pocketbank/channel/api/AccountController.java
 M src/test/java/com/pocketbank/channel/api/AccountControllerTest.java
?? docs/changes/03-deposit-4b.md
?? src/test/java/com/pocketbank/CommittedAccounts.java
```

## 남은 작업

- 정리 헬퍼 통합: `AccountServiceTest`, `AccountApiTest`를 `CommittedAccounts`로 옮기고, auto-commit 설명을 헬퍼 한 곳에만 둔다
- 레슨 3a 복식부기(계정과목 테이블, 차대 일치 Java + DB)
- 레슨 4: 없는 계좌 404, 오류 응답 `instance`에서 계좌번호 제거

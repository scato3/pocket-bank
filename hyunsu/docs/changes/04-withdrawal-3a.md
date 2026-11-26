# 레슨 4 · ③-a 출금 서비스·정문 (잔액 차감과 출금 전표를 한 트랜잭션에)

- 범위: `AccountService.withdraw`(`@Transactional`)가 계좌를 찾고(`ACCOUNT_NOT_FOUND`), 엔티티로 출금하고(`INVALID_AMOUNT`·`INSUFFICIENT_BALANCE`), 출금 전표를 저장한다. 정문 `AccountApi.withdraw`는 전달만 한다. HTTP API는 ③-b
- 상태: 커밋 전
- 계획 변경: ③(출금 서비스·정문·HTTP API)을 ③-a(서비스·정문) → ③-b(HTTP API)로 나눴다. 한 번에 하면 운영 3개·테스트 2~3개다
- 코드 파일 3개: 운영 `AccountService`·`AccountApi`(주석 포함), 테스트 `AccountServiceTest`

---

## 운영 코드

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/AccountApi.java b/hyunsu/src/main/java/com/pocketbank/account/AccountApi.java
--- a/hyunsu/src/main/java/com/pocketbank/account/AccountApi.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/AccountApi.java
@@ -6,7 +6,7 @@ import org.springframework.stereotype.Component;
 
 // 계정계의 정문
 // 트랜잭션 경계는 서비스 메서드가 갖고 여기서는 전달만 한다. 여기에 readOnly 를 걸면 서비스가 읽기 전용
-// 트랜잭션에 합류해 개설·입금의 쓰기가 실패한다 (AccountApiTest 가 확인)
+// 트랜잭션에 합류해 개설·입금·출금의 쓰기가 실패한다 (AccountApiTest 가 개설·입금으로 확인)
 @Component
 public class AccountApi {
 
@@ -23,4 +23,8 @@ public class AccountApi {
     public AccountResult deposit(String accountNumber, BigDecimal amount) {
         return accountService.deposit(accountNumber, amount);
     }
+
+    public AccountResult withdraw(String accountNumber, BigDecimal amount) {
+        return accountService.withdraw(accountNumber, amount);
+    }
 }
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
@@ -50,6 +50,17 @@ public class AccountService {
         return toResult(account);
     }
 
+    // 트랜잭션이 필요한 이유와 락이 없는 문제(레슨 5)는 deposit 과 같다. 동시 출금은 AccountEntity.withdraw 참고
+    @Transactional
+    public AccountResult withdraw(String accountNumber, BigDecimal amount) {
+        AccountEntity account = accountRepository
+                .findByAccountNumber(accountNumber)
+                .orElseThrow(() -> new BusinessException(ErrorCode.ACCOUNT_NOT_FOUND));
+        BigDecimal won = account.withdraw(amount);
+        journalEntryRepository.save(JournalEntryEntity.withdrawal(account.getId(), won, Instant.now(clock)));
+        return toResult(account);
+    }
+
     // 엔티티 getter 가 이 패키지 안에서만 보이므로 결과 객체로의 변환은 여기서 한다
     private static AccountResult toResult(AccountEntity account) {
         return new AccountResult(
```

- `AccountService.withdraw`: `deposit`과 같은 모양이다. 엔티티가 돌려준 정수 금액(`won`)을 전표에 적어 잔액과 원장이 같은 금액을 쓴다. 트랜잭션이 필요한 이유와 락이 없는 문제는 `deposit` 주석에 있어 반복하지 않고 가리키기만 한다
- `AccountApi.withdraw`: 채널계가 부를 정문. 트랜잭션은 서비스가 연다. 정문 주석의 "readOnly를 걸면 쓰기가 실패한다"에 출금을 넣었다

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `AccountServiceTest` | 출금하면 잔액 700, 원장 줄이 [현금 차변 1000, 고객예금 대변 1000, 고객예금 차변 300, 현금 대변 300] |
| | 트랜잭션 밖에서 입금·출금하면 둘 다 커밋되고(V4 차대 트리거 통과) 대사 불일치 목록에 없음. 대사 확인을 위해 `LedgerReconciliation`을 `@Import`에 추가 |
| | 출금 원장 저장이 실패하면 예외가 나고 잔액 1000·원장 줄 1개(입금분) 그대로 |
| | 잔액보다 큰 출금은 `INSUFFICIENT_BALANCE`, 원장 저장은 입금분 1번만 |
| | 없는 계좌 출금은 `ACCOUNT_NOT_FOUND`, 원장 저장 없음 |
| | 원장 줄을 읽는 헬퍼 `journalLinesOf` 추가, 기존 입금 테스트의 같은 SQL도 이 헬퍼로 |

## 검증

- 재현: 트랜잭션도 원장 저장도 없는 첫 `withdraw`로 테스트를 돌리자 3개 실패
  - 원장 줄에 출금 전표가 없다
  - 트랜잭션 밖에서는 잔액 변경이 저장되지 않아 1000 그대로다(`expected: "700" but was: "1000"`)
  - 원장 저장 실패를 만들어도 원장을 부르지 않으니 예외가 없다
- 수정 후: `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 130개 통과(실패·에러 0). 서브 에이전트 반영 뒤 다시 실행해도 같다

### 서브 에이전트 검증

| 구분 | 지적 | 처리 |
|---|---|---|
| must-fix | 없음. 정문 → 서비스 프록시라 자기 호출 문제 없음, 업무 오류·원장 저장 실패 모두 `RuntimeException`이라 롤백, 원장은 추가만 하고 정수 금액을 적음 | — |
| should | 정문 주석 "개설·입금의 쓰기가 실패한다"에 출금이 없다 | "개설·입금·출금"으로, 테스트가 확인하는 범위(개설·입금)도 적음 |
| should | `AccountApiTest`에 출금이 없어 정문이 잘못 이어져도(예: `withdraw`가 `deposit`을 부름) 잡지 못한다 | ③-b에서 잡는다. `AccountControllerTest`는 실제 빈으로 HTTP → 정문 → 서비스 → DB를 거치므로 출금 API 테스트가 이 연결을 확인한다 |
| nit | 기존 입금 테스트에 `journalLinesOf`와 같은 SQL이 남아 있다 | 헬퍼로 바꿈 |
| nit | 원장 저장 실패 테스트에 대사 확인을 더할 수 있다 | 그대로. 잔액·줄 수 확인으로 충분 |
| nit | 서비스 수준의 출금 금액 거부 테스트가 없다 | 그대로. 엔티티 테스트가 규칙을, 잔액 부족 테스트가 "거부되면 원장 없음" 경로를 덮는다 |
| 참고 | 레슨 5에서 `findByAccountNumber`를 락 조회로 바꿀 때 첫 조회로 둬야 한다(`lock-first-query`). 지금은 출금 전에 다른 조회가 없다 | 레슨 5에서 |

## 바뀐 파일

- `src/main/java/com/pocketbank/account/domain/AccountService.java`
- `src/main/java/com/pocketbank/account/AccountApi.java`
- `src/test/java/com/pocketbank/account/domain/AccountServiceTest.java`
- `ROADMAP.md`, `docs/changes/04-withdrawal.md`, 이 문서

## 남은 작업

- ③-b 출금 HTTP API: `POST /api/accounts/{accountNumber}/withdrawals`, 성공 200 + 잔액, 잔액 부족 422 `INSUFFICIENT_BALANCE`, 실패 시 잔액 그대로
- 레슨 5: 동시 출금

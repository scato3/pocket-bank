# 레슨 4 · ②-a 출금 규칙 (AccountEntity.withdraw, 잔액 부족은 422 INSUFFICIENT_BALANCE)

- 범위: 엔티티에 출금 도메인 메서드를 만든다. 금액 규칙은 입금과 같고(`INVALID_AMOUNT`), 잔액보다 큰 출금은 `BusinessException(INSUFFICIENT_BALANCE)`(422)다. 원장 기록·서비스·API는 다음 묶음
- 상태: 커밋 전
- 계획 변경: ②(출금 규칙과 전표)를 ②-a(출금 규칙) → ②-b(출금 전표 + V6 마이그레이션)로 나눴다. 한 번에 하면 운영 4개(엔티티 2·마이그레이션·`ErrorCode`)와 테스트 2~3개라 묶음당 2~3개 한도를 넘는다
- 코드 파일 3개: 운영 `ErrorCode`·`AccountEntity`, 테스트 `AccountEntityTest`

---

## 운영 코드

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java
@@ -120,7 +120,6 @@ class AccountEntity {
     }
 
     // 동시 입금으로 최댓값을 넘는 경우는 락(레슨 5) 전이라 DB 의 numeric field overflow 가 마지막 방어선이다
-    // 검사를 통과한 금액(scale 0)을 돌려준다. 원장에는 이 값을 적어 잔액과 원장이 같은 금액을 쓰게 한다
     BigDecimal deposit(BigDecimal amount) {
         BigDecimal won = requireWholeWon(amount);
         BigDecimal newBalance = balance.add(won);
@@ -131,8 +130,20 @@ class AccountEntity {
         return won;
     }
 
+    // 금액 형식을 먼저 본다. 잔액 0 인 계좌에 100.5 를 출금하면 "잔액 부족"이 아니라 "금액 오류"로 안내한다
+    // 잔액 확인과 차감은 같은 락 안에 있어야 한다. 락 전(레슨 5)이라 동시 출금 둘이 같은 잔액을 보고 함께 통과할 수 있다
+    BigDecimal withdraw(BigDecimal amount) {
+        BigDecimal won = requireWholeWon(amount);
+        if (balance.compareTo(won) < 0) {
+            throw new BusinessException(ErrorCode.INSUFFICIENT_BALANCE);
+        }
+        this.balance = balance.subtract(won);
+        return won;
+    }
+
     // NUMERIC(19,0) 은 소수를 거부하지 않고 반올림해 저장한다(100.5 → 101). 그래서 저장 전에 여기서 거부한다
     // 100.0, 1E+3 처럼 소수부가 0인 표현은 정수로 보고 scale 0 으로 맞춘다
+    // deposit·withdraw 는 이 값을 돌려준다. 원장에는 이 값을 적어 잔액과 원장이 같은 금액을 쓰게 한다
     private static BigDecimal requireWholeWon(BigDecimal amount) {
         if (amount == null || amount.signum() <= 0) {
             throw new BusinessException(ErrorCode.INVALID_AMOUNT);
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java b/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
--- a/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
@@ -10,8 +10,9 @@ public enum ErrorCode {
     INVALID_OWNER_NAME(HttpStatus.BAD_REQUEST, "예금주 이름을 확인해 주세요"),
     INVALID_AMOUNT(HttpStatus.BAD_REQUEST, "금액을 확인해 주세요"),
     ACCOUNT_NOT_FOUND(HttpStatus.NOT_FOUND, "계좌를 찾을 수 없습니다"),
-    // 금액 자체는 맞지만 지금 계좌 상태로는 처리할 수 없다. 형식 오류(400)와 나눠 422 로 둔다
+    // 아래 둘은 금액 자체는 맞지만 지금 계좌 상태로는 처리할 수 없다. 형식 오류(400)와 나눠 422 로 둔다
     BALANCE_LIMIT_EXCEEDED(HttpStatus.UNPROCESSABLE_CONTENT, "잔액 한도를 넘어 입금할 수 없습니다"),
+    INSUFFICIENT_BALANCE(HttpStatus.UNPROCESSABLE_CONTENT, "잔액이 부족합니다"),
     INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "일시적인 오류가 발생했습니다");
 
     private final HttpStatus status;
```

- `ErrorCode`: `INSUFFICIENT_BALANCE`(422)를 추가했다. 422 주석을 "아래 둘은 …"으로 고쳐 `BALANCE_LIMIT_EXCEEDED`와 이 코드에 함께 걸리게 했다
- `AccountEntity.withdraw`: 입금과 같은 `requireWholeWon`으로 금액을 먼저 검사하고, `compareTo`로 잔액과 비교한다. 정수로 맞춘 금액을 돌려줘 ②-b의 원장이 같은 값을 쓰게 한다. 이 설명은 `deposit` 위에 있던 것을 `requireWholeWon` 위로 옮겨 두 메서드에 한 번만 적었다
- 잔액 확인과 차감이 같은 락 안에 있어야 한다는 규칙(`lock-check-inside-lock`)은 아직 지키지 못한다. 주석에 적고 레슨 5에서 막는다

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `AccountEntityTest` | 출금하면 잔액이 줄고 정수 금액(`3E+2` → `300`, scale 0)을 돌려줌 / 잔액과 같은 금액은 출금됨(경계) / 잔액보다 1원 큰 출금은 `INSUFFICIENT_BALANCE`이고 잔액 그대로 / 0·음수·소수·지수가 큰 값·null은 잔액 0 계좌에서도 `INVALID_AMOUNT`(금액 검사가 먼저) |

## 검증

- 재현: `ErrorCode`와 검사 없는 `withdraw`(빼기만)를 먼저 두고 테스트를 쓰자 3개 실패. 1001원 출금과 0·소수 금액이 예외 없이 통과했고, 반환값이 `3E+2` 그대로였다
- 수정 후: `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 122개 통과(실패·에러 0)

### 서브 에이전트 검증

| 구분 | 지적 | 처리 |
|---|---|---|
| must-fix | 레슨 문서가 "DB는 음수를 막지 않는다"고 적었다. V1에 `ck_accounts_balance_non_negative`(`balance >= 0`)가 있다 | 리뷰 전에 직접 V1을 확인해 고침. Q13의 "잔액이 음수가 됩니다"도 "DB CHECK에 걸려 500"으로 |
| must-fix | 레슨 문서 머리의 테스트 개수가 113개로 남아 있다 | 122개로 |
| should | "원장에 이 값을 적는다" 주석이 `deposit`에만 있다 | `requireWholeWon` 위로 옮김 |
| should | `ErrorCode`의 422 주석이 어디까지 걸리는지 애매하다 | "아래 둘은 …"으로 |
| 보강 | 동시 출금 설명에 결과가 없다 | "1,600원 나갔는데 잔액 200원(lost update), 음수가 아니라 CHECK도 못 막음" 추가 |
| nit | 반복문 테스트가 실패한 금액을 보여 주지 않는다 | 그대로. 입금 쪽 테스트와 같은 방식 |
| nit | 경계값 테스트가 반환값을 보지 않는다 | 그대로. 첫 테스트가 본다 |
| nit | 계좌 상태 검사가 없다(지금은 `ACTIVE`뿐) | ROADMAP 레슨 8에 "상태 추가 때 `deposit`·`withdraw`에 함께" 적음 |

## 바뀐 파일

- `src/main/java/com/pocketbank/shared/ErrorCode.java`
- `src/main/java/com/pocketbank/account/domain/AccountEntity.java`
- `src/test/java/com/pocketbank/account/domain/AccountEntityTest.java`
- `ROADMAP.md`, `docs/changes/04-withdrawal.md`, 이 문서

## 남은 작업

- ②-b 출금 전표: `JournalEntryEntity.withdrawal`(차변 고객예금 / 대변 현금), `EntryType.WITHDRAWAL`, V6에서 `ck_journal_entries_entry_type`에 `WITHDRAWAL` 추가
- ③ 출금 서비스·정문·API(422 `INSUFFICIENT_BALANCE`), 원장 ↔ 잔액 대사가 출금 뒤에도 맞는지
- 레슨 5: 동시 출금(잔액 확인과 차감을 같은 락 안에서)

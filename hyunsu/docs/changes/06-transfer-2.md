# 레슨 6 · ② 이체 서비스 (데드락 재현 → 계좌번호 순서로 잠금)

- 범위: `AccountService.transfer`. 같은 계좌 이체를 거부하고, 두 계좌를 계좌번호 순서로 잠근 뒤 출금·입금·이체 전표를 한 트랜잭션에 처리한다. 정문·HTTP API는 ③
- 상태: 커밋 전
- 코드 파일 5개: 운영 `ErrorCode`·`AccountService`·`GlobalExceptionHandler`(주석만), 테스트 `AccountServiceTest`·`AccountConcurrencyTest`. 이체 기본 동작(서비스 테스트)과 데드락(동시성 테스트)은 테스트 성격이 달라 각자의 클래스에 둔다. 전역 처리기는 "데드락은 실행 확인 전"이던 주석을 이번 재현으로 확인한 사실로 바꿨다

---

## 운영 코드

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
@@ -61,6 +61,33 @@ public class AccountService {
         return toResult(account);
     }
 
+    // 두 계좌를 요청 방향이 아니라 계좌번호 순서로 잠근다. 요청 방향대로 잠그면 A→B 와 B→A 가 서로 상대가 쥔 락을
+    // 기다려 데드락이 난다(재현 기록: docs/changes/06-transfer-2.md, 양방향 100건 중 82건 40P01)
+    // 순서는 모든 거래가 같기만 하면 된다. 잠그기 전에는 id 를 모르니 유일한 계좌번호를 쓴다
+    // 함정: 여러 계좌를 잠그는 곳은 모두 계좌번호 순서를 쓴다. id 순서는 계좌번호 순서와 다를 수 있어 섞으면 다시 데드락이 난다
+    @Transactional
+    public AccountResult transfer(String fromAccountNumber, String toAccountNumber, BigDecimal amount) {
+        if (fromAccountNumber.equals(toAccountNumber)) {
+            throw new BusinessException(ErrorCode.SAME_ACCOUNT_TRANSFER);
+        }
+        boolean senderFirst = fromAccountNumber.compareTo(toAccountNumber) < 0;
+        AccountEntity first = lockAccount(senderFirst ? fromAccountNumber : toAccountNumber);
+        AccountEntity second = lockAccount(senderFirst ? toAccountNumber : fromAccountNumber);
+        AccountEntity sender = senderFirst ? first : second;
+        AccountEntity receiver = senderFirst ? second : first;
+        BigDecimal won = sender.withdraw(amount);
+        receiver.deposit(won);
+        journalEntryRepository.save(
+                JournalEntryEntity.transfer(sender.getId(), receiver.getId(), won, Instant.now(clock)));
+        return toResult(sender);
+    }
+
+    private AccountEntity lockAccount(String accountNumber) {
+        return accountRepository
+                .findForUpdateByAccountNumber(accountNumber)
+                .orElseThrow(() -> new BusinessException(ErrorCode.ACCOUNT_NOT_FOUND));
+    }
+
     // 엔티티 getter 가 이 패키지 안에서만 보이므로 결과 객체로의 변환은 여기서 한다
     private static AccountResult toResult(AccountEntity account) {
         return new AccountResult(
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java b/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
--- a/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
@@ -9,6 +9,7 @@ public enum ErrorCode {
     METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "지원하지 않는 요청 방식입니다"),
     INVALID_OWNER_NAME(HttpStatus.BAD_REQUEST, "예금주 이름을 확인해 주세요"),
     INVALID_AMOUNT(HttpStatus.BAD_REQUEST, "금액을 확인해 주세요"),
+    SAME_ACCOUNT_TRANSFER(HttpStatus.BAD_REQUEST, "같은 계좌로는 이체할 수 없습니다"),
     ACCOUNT_NOT_FOUND(HttpStatus.NOT_FOUND, "계좌를 찾을 수 없습니다"),
     // 아래 둘은 금액 자체는 맞지만 지금 계좌 상태로는 처리할 수 없다. 형식 오류(400)와 나눠 422 로 둔다
     BALANCE_LIMIT_EXCEEDED(HttpStatus.UNPROCESSABLE_CONTENT, "잔액 한도를 넘어 입금할 수 없습니다"),
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java b/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
--- a/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
@@ -29,7 +29,7 @@ class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
     }
 
     // 락 대기 상한(lock_timeout, 55P03)을 넘기면 CannotAcquireLockException 이 온다(AccountConcurrencyTest 가 확인)
-    // 데드락(40P01)도 소스상 같은 예외로 온다(실행 확인은 레슨 6). 클래스 이름이 같아 SQLState 로 둘을 구분한다
+    // 데드락(40P01)도 같은 예외로 온다(확인: 레슨 6 ② 재현, docs/changes/06-transfer-2.md). 클래스 이름이 같아 SQLState 로 둘을 구분한다
     // 서버 버그가 아니라 혼잡이라 ERROR 대신 WARN 이다. 예외 메시지에는 SQL 이 있어 응답·로그에 싣지 않는다
     @ExceptionHandler(PessimisticLockingFailureException.class)
     ResponseEntity<Object> handleLockConflict(PessimisticLockingFailureException e) {
```

- `ErrorCode.SAME_ACCOUNT_TRANSFER`(400): 같은 계좌 이체는 고객이 고칠 수 있는 입력 오류다
- `AccountService.transfer`: 요청 방향이 아니라 계좌번호 순서로 두 계좌를 잠근다. 잠그기 전에는 id를 모르고, 계좌번호는 유일하며 형식이 고정이라 문자열 비교로 순서가 하나로 정해진다. 잠근 뒤 보내는 쪽 `withdraw`, 받는 쪽 `deposit`, 이체 전표 저장. 함정으로 "여러 계좌를 잠그는 곳은 모두 계좌번호 순서"를 주석에 남겼다(id 순서와 섞으면 다시 데드락)
- `lockAccount`: 락 조회 + `ACCOUNT_NOT_FOUND`를 한 곳에 모았다(이체에서 두 번 쓴다)
- `GlobalExceptionHandler`: 주석만. 데드락(40P01)이 `CannotAcquireLockException`으로 오는 것을 이번 재현에서 확인했다(지금 테스트는 데드락 0건을 확인하므로 재현 기록은 이 문서를 가리킨다)

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `AccountServiceTest` | 이체하면 보내는 계좌 700·받는 계좌 300, 결과는 보내는 계좌, 받는 계좌의 원장 줄은 이체 전표 두 줄(차변 보내는 쪽·대변 받는 쪽) |
| | 같은 계좌 이체는 `SAME_ACCOUNT_TRANSFER`, 원장 저장은 입금분만 |
| | 잔액보다 큰 이체는 `INSUFFICIENT_BALANCE`, 두 계좌·원장 그대로 |
| | 보내는 쪽·받는 쪽이 없는 계좌면 `ACCOUNT_NOT_FOUND`, 원장 그대로(먼저 잠그는 쪽이 없는 경우도 포함) |
| | 커밋 경로: 받는 계좌가 한도를 넘으면 이미 줄인 보내는 계좌도 롤백(보내는 1000·받는 최댓값 그대로, 원장은 입금분만) |
| | 커밋 경로: 이체 원장 저장이 실패하면 두 계좌 잔액·원장 그대로 |
| `AccountConcurrencyTest` | 양방향 이체 100건(A→B 50, B→A 50)을 8개 스레드로 동시에 → 실패 없음, 두 계좌 10,000원 그대로, 이체 전표 100개, 대사 일치. 실패 시 예외와 SQLState를 함께 보여 주는 `describe`(전역 처리기와 같은 `getMostSpecificCause`). 상대 계좌도 `@AfterEach`에서 지운다 |

## 검증

- 재현: 요청 방향대로 잠그는 첫 버전에서 동시성 테스트 실패. 100건 중 89건 실패(`CannotAcquireLockException(40P01)` 82건, `(55P03)` 7건), 34.5초, 로그에 `deadlock detected` 82번. 기본 동작 테스트는 통과
- 수정 후: 동시성 테스트를 `--rerun`으로 세 번 강제 실행해 모두 통과(약 1.5초, `deadlock detected` 0번). 처음 세 번은 Gradle이 테스트를 다시 돌리지 않아(시간이 1.525초로 똑같았다) `--rerun`으로 다시 확인했다
- `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 155개 통과(실패·에러 0, 서브 에이전트 반영 후)

### 서브 에이전트 검증

| 구분 | 지적 | 처리 |
|---|---|---|
| must-fix | 없음. 계좌번호 문자열 비교는 행 하나에 키 하나라 전순서, 두 락 조회가 첫 조회, 잔액 확인은 두 락 안, 실패는 모두 롤백, 받는 쪽 잔액은 응답에 안 나감 | — |
| should | 받는 계좌 한도 초과(보내는 쪽을 이미 바꾼 뒤 실패하는 유일한 경로)의 롤백을 커밋 경로로 확인한 테스트가 없다 | 커밋 경로 테스트 추가. 이체 원장 저장 실패 롤백도 추가 |
| should | 동시성 테스트의 상대 계좌 주석 논리가 어긋나고 `CommittedAccounts` 한계 설명과 겹친다 | "상대 계좌도 커밋되므로 따로 지운다"로 |
| should | 순서 기준을 한 곳에 두라는 경고가 없다. id 순서로 잠그는 코드가 나중에 섞이면 다시 데드락 | 함정 주석 추가 |
| nit | 재현 기록을 "확인: 테스트"로 가리키지만 지금 테스트는 데드락 0건을 본다 | 서비스·전역 처리기 주석이 이 문서를 가리키게 |
| nit | 없는 계좌 테스트가 "먼저 잠그는 쪽이 없는" 경로를 안 탄다 | 발급되지 않는 `100-0000000000`으로 |
| nit | `describe`가 원인을 직접 돈다 | `NestedExceptionUtils.getMostSpecificCause`로 |
| nit | 상수 `REQUESTS`(8)를 스레드 수로 쓴다 | 주석으로 표시 |
| nit | null 계좌번호는 NPE(500), 같은 계좌 검사가 없는 계좌보다 먼저, 없는 계좌가 보내는 쪽인지 받는 쪽인지 구분 안 됨 | ③에서 요청 검증(`@NotBlank`)과 함께 정한다 |

## 바뀐 파일

- `src/main/java/com/pocketbank/shared/ErrorCode.java`
- `src/main/java/com/pocketbank/account/domain/AccountService.java`
- `src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java` (주석만)
- `src/test/java/com/pocketbank/account/domain/AccountServiceTest.java`
- `src/test/java/com/pocketbank/account/domain/AccountConcurrencyTest.java`
- `ROADMAP.md`, `docs/changes/06-transfer.md`, 이 문서

## 남은 작업

- ③ 이체 HTTP API: 정문 `AccountApi.transfer`, `POST /api/accounts/{accountNumber}/transfers`, 요청 검증(받는 계좌 `@NotBlank`), 없는 계좌가 받는 쪽일 때의 안내

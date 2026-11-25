# 레슨 3 · ③-b 입금 서비스

- 범위: 잔액 변경과 원장 저장을 한 트랜잭션으로 묶은 `AccountService.deposit`. 계정계 정문(`AccountApi`)과 HTTP 입금 API는 ④
- 검증: `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 70개 통과
- 상태: 커밋 전

---

## 1. `src/main/java/com/pocketbank/account/domain/AccountService.java`

```diff
@@ -1,6 +1,7 @@
 package com.pocketbank.account.domain;
 
 import com.pocketbank.account.AccountResult;
+import java.math.BigDecimal;
 import java.time.Clock;
 import java.time.Instant;
 import org.springframework.stereotype.Service;
@@ -11,10 +12,13 @@ import org.springframework.transaction.annotation.Transactional;
 public class AccountService {
 
     private final AccountRepository accountRepository;
+    private final JournalEntryRepository journalEntryRepository;
     private final Clock clock;
 
-    public AccountService(AccountRepository accountRepository, Clock clock) {
+    public AccountService(
+            AccountRepository accountRepository, JournalEntryRepository journalEntryRepository, Clock clock) {
         this.accountRepository = accountRepository;
+        this.journalEntryRepository = journalEntryRepository;
         this.clock = clock;
     }
 
@@ -30,6 +34,20 @@ public class AccountService {
         return toResult(saved);
     }
 
+    // 잔액 변경과 원장 저장을 한 트랜잭션으로 묶는다. 원장 저장이 실패하면 잔액 변경도 롤백된다
+    // 트랜잭션이 없으면 조회가 끝난 계좌는 영속성 컨텍스트에서 떨어져 잔액 변경이 저장되지 않고, 이를 save 로 메우면
+    // 그 save 가 따로 커밋돼 원장 저장이 실패해도 잔액만 늘어난다 (AccountServiceTest 가 두 경우 모두 확인)
+    // 락 없이 읽으므로 같은 계좌에 동시에 입금하면 한쪽 변경이 사라질 수 있다. 레슨 5 에서 막는다
+    @Transactional
+    public AccountResult deposit(String accountNumber, BigDecimal amount) {
+        AccountEntity account = accountRepository
+                .findByAccountNumber(accountNumber)
+                .orElseThrow(() -> new IllegalArgumentException("account not found"));
+        BigDecimal won = account.deposit(amount);
+        journalEntryRepository.save(JournalEntryEntity.deposit(account.getId(), won, Instant.now(clock)));
+        return toResult(account);
+    }
+
     // 엔티티 getter 가 이 패키지 안에서만 보이므로 결과 객체로의 변환은 여기서 한다
     private static AccountResult toResult(AccountEntity account) {
         return new AccountResult(
```

- **왜 `@Transactional`인가:** 계좌 조회, 잔액 변경, 원장 저장을 하나로 묶어야 원장 저장이 실패했을 때 잔액 변경도 함께 롤백된다
- **왜 `accountRepository.save(account)`가 없나:** 트랜잭션 안에서 읽은 엔티티는 영속성 컨텍스트가 관리한다. 커밋할 때 바뀐 필드를 찾아 UPDATE를 보낸다(변경 감지). 트랜잭션 없이 `save`로 메우면 그 `save`가 따로 커밋되어, 원장이 실패해도 잔액만 늘어난다. 둘 다 재현했다(아래)
- **왜 `won`을 원장에 넘기나:** 처음에는 받은 `amount`를 그대로 넘겼다. `1E+3`처럼 정수인데 표현이 다른 금액은 DB가 1000으로 저장하니 당장 틀리지는 않는다. 하지만 원장 쪽 금액 검사가 "엔티티 `deposit`을 먼저 부른다"는 호출 순서에만 기대게 된다. 엔티티가 검사를 통과시킨 값을 돌려받아 잔액과 원장이 같은 값을 쓰게 했다(서브 에이전트 지적)
- **결과 변환 위치:** `toResult`가 트랜잭션 안에서 실행된다. `open-in-view: false`라 트랜잭션 밖에서는 지연 로딩이 실패한다. 지금 계좌에는 지연 로딩 필드가 없지만 위치를 지켜 둔다
- **알고 넘어가는 것:** 락 없이 읽는다(동시 입금 lost update는 레슨 5). 없는 계좌는 임시로 `IllegalArgumentException`(레슨 4에서 업무 오류로 바꾼다)

## 2. `src/main/java/com/pocketbank/account/domain/AccountEntity.java`

```diff
@@ -112,13 +112,15 @@ class AccountEntity {
     }
 
     // 동시 입금으로 최댓값을 넘는 경우는 락(레슨 5) 전이라 DB 의 numeric field overflow 가 마지막 방어선이다
-    void deposit(BigDecimal amount) {
+    // 검사를 통과한 금액(scale 0)을 돌려준다. 원장에는 이 값을 적어 잔액과 원장이 같은 금액을 쓰게 한다
+    BigDecimal deposit(BigDecimal amount) {
         BigDecimal won = requireWholeWon(amount);
         BigDecimal newBalance = balance.add(won);
         if (newBalance.compareTo(MAX_BALANCE) > 0) {
             throw new IllegalArgumentException("balance must be at most " + MAX_BALANCE);
         }
         this.balance = newBalance;
+        return won;
     }
 
     // NUMERIC(19,0) 은 소수를 거부하지 않고 반올림해 저장한다(100.5 → 101). 그래서 저장 전에 여기서 거부한다
@@ -139,6 +141,10 @@ class AccountEntity {
         return stripped.setScale(0);
     }
 
+    Long getId() {
+        return id;
+    }
+
     String getAccountNumber() {
         return accountNumber;
     }
```

- `deposit`이 검사를 통과한 금액(scale 0)을 돌려준다. 서비스는 이 값을 원장에 적는다
- `getId`: 원장 분개 줄에 계좌 ID를 적으려고 추가했다. 패키지 안에서만 보인다. 결과 객체(`AccountResult`)에는 싣지 않는다

## 3. `ROADMAP.md`, `docs/changes/03-deposit.md`

- ROADMAP: ③-b를 ✅로 바꿨다
- 레슨 정리 문서: 한눈에 보기, 2-5, 재현 → 수정, 면접 Q14~Q16을 추가했다

---

## 테스트 변경 (코드는 생략)

| 파일 | 바꾼 것 | 왜 |
|---|---|---|
| `AccountServiceTest.java` | 입금하면 잔액 1000, 원장 줄이 `CASH:DEBIT:1000`, `CUSTOMER_DEPOSIT:CREDIT:1000` | 정상 흐름 |
| `AccountServiceTest.java` | 테스트 트랜잭션 밖에서 입금하면 잔액과 원장이 실제로 커밋된다 | 테스트 트랜잭션 안에서는 서비스에 `@Transactional`이 없어도 통과한다 |
| `AccountServiceTest.java` | `@MockitoSpyBean`으로 원장 `save`가 예외를 던지게 하면 잔액 0, 원장 0줄 | "잔액만 늘어남" 재현과 롤백 확인. 혼자서는 `@Transactional` 제거를 못 잡아 위 테스트와 짝(주석에 적음) |
| `AccountServiceTest.java` | `1E+3` 입금 시 원장 엔티티에 넘긴 금액이 scale 0, `1000` | DB 값으로는 구분이 안 되어 넘긴 값을 직접 본다 |
| `AccountServiceTest.java` | 100.5, 없는 계좌는 거부하고 원장 `save`를 부르지 않는다 | 거부가 원장보다 먼저 일어나는지 |
| `AccountServiceTest.java` | 커밋된 데이터를 `TransactionTemplate` 안에서 줄 → 전표 → 계좌 순서로 지운다 | 외래 키 순서. 트랜잭션 밖에서 지우면 커밋되지 않는다(아래) |

## 재현 → 통과

- `@Transactional` 없이 작성: 커밋 테스트가 `expected "1000" but was "0"`. 조회가 끝난 계좌가 영속성 컨텍스트에서 떨어져 잔액 변경이 저장되지 않았다. 원장은 저장됐다
- 흔한 우회로 `accountRepository.save(account)` 추가: 이번엔 롤백 테스트가 `expected "0" but was "1000"`. 원장 저장은 실패했는데 잔액만 늘었다
- `save`를 빼고 `@Transactional`: 모두 통과
- 원장에 받은 `amount`를 그대로 넘김: 정수 금액 테스트 실패 → `won`을 넘기자 통과
- 테스트 정리 중 발견: 트랜잭션 밖에서 `JdbcClient`로 지운 줄이 `deleted=2`라고 나온 뒤에도 다음 테스트에서 그대로 있었다. `application.yml`의 `hikari.auto-commit: false` 때문에 커밋되지 않고, 커넥션을 반납할 때 롤백된다. 그래서 전표를 지울 때 "아직 줄이 참조 중"이라는 외래 키 오류가 났다. `TransactionTemplate`으로 감싸 해결

## 서브 에이전트 검증

트랜잭션 경계(프록시 경유, 자기 호출 없음, readOnly 아님, RuntimeException 롤백), 트랜잭션 안의 결과 변환, `Clock` 주입, 원장은 추가만, spy가 테스트마다 초기화되는 점, 정리 순서는 문제없다고 확인됐다.

| # | 지적 | 반영 |
|---|---|---|
| 1 | 롤백 테스트는 `@Transactional`을 지워도 통과한다(실측). 커밋 테스트와 짝이어야 잡힌다 | 롤백 테스트에 한계 주석 추가 |
| 2 | 원장 금액 검사가 호출 순서에만 기댄다 | `deposit`이 정규화한 금액을 돌려주고 원장에 그 값을 넘김. 테스트 추가 |
| 3 | 기존 `AccountApiTest:59-62`, `AccountControllerTest:33`의 정리 `DELETE`가 트랜잭션 밖이라 실제로 지우지 못한다(임시 테스트로 확인 후 되돌림) | 이번 묶음 범위 밖(파일 수 제한). 남은 작업에 기록 |
| 4 | nit: `accountIdOf`가 `try` 밖이라 그 조회가 실패하면 계좌가 남는다 | 변경 없음. 개설 직후 조회라 실패 가능성이 낮다 |

## 바뀐 파일

```
 M ROADMAP.md
 M docs/changes/03-deposit.md
 M src/main/java/com/pocketbank/account/domain/AccountEntity.java
 M src/main/java/com/pocketbank/account/domain/AccountService.java
 M src/test/java/com/pocketbank/account/domain/AccountServiceTest.java
?? docs/changes/03-deposit-3b.md
```

## 남은 작업

- 기존 테스트 정리 버그: `AccountApiTest`, `AccountControllerTest`의 `DELETE`를 트랜잭션 안에서 실행. 지금은 커밋된 계좌가 공유 컨테이너에 쌓인다. 원장 줄이 있는 계좌를 지우게 되면 외래 키 오류도 난다
- ④ 계정계 정문(`AccountApi.deposit`)과 채널계 HTTP 입금 API
- 레슨 4: 없는 계좌·금액 거부를 `BusinessException`으로(없는 계좌는 404 계열)
- 레슨 5: 입금 조회를 락 조회로

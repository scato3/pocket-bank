# 레슨 5 · ① 동시 출금 재현 → 비관적 락

- 범위: 같은 계좌에 동시에 온 입금·출금이 서로의 변경을 덮어쓰는 lost update를 테스트로 재현하고, 입금·출금의 첫 조회를 비관적 락(`PESSIMISTIC_WRITE`, PostgreSQL에서는 `FOR NO KEY UPDATE`)으로 바꿔 막는다
- 상태: 커밋 전
- 코드 파일 4개: 운영 `AccountRepository`·`AccountService`·`AccountEntity`(주석만), 테스트 `AccountConcurrencyTest`(새 파일). 엔티티 주석은 락 전제를 적어 둔 문장이라 락을 넣으면서 함께 고쳐야 틀린 말이 남지 않는다
- 계획: 레슨 5를 ① 비관적 락 → ② 락 대기 상한(`lock_timeout`) → ③ 낙관적 락과 비교로 나눴다(ROADMAP)

---

## 운영 코드

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java
@@ -119,7 +119,6 @@ class AccountEntity {
         return Character.isWhitespace(c) || Character.isSpaceChar(c);
     }
 
-    // 동시 입금으로 최댓값을 넘는 경우는 락(레슨 5) 전이라 DB 의 numeric field overflow 가 마지막 방어선이다
     BigDecimal deposit(BigDecimal amount) {
         BigDecimal won = requireWholeWon(amount);
         BigDecimal newBalance = balance.add(won);
@@ -131,7 +130,7 @@ class AccountEntity {
     }
 
     // 금액 형식을 먼저 본다. 잔액 0 인 계좌에 100.5 를 출금하면 "잔액 부족"이 아니라 "금액 오류"로 안내한다
-    // 잔액 확인과 차감은 같은 락 안에 있어야 한다. 락 전(레슨 5)이라 동시 출금 둘이 같은 잔액을 보고 함께 통과할 수 있다
+    // 잔액 확인과 차감은 같은 락 안에 있어야 한다. 호출하는 쪽이 계좌를 잠그고 읽는다(AccountRepository.findForUpdateByAccountNumber)
     BigDecimal withdraw(BigDecimal amount) {
         BigDecimal won = requireWholeWon(amount);
         if (balance.compareTo(won) < 0) {
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountRepository.java b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountRepository.java
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountRepository.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountRepository.java
@@ -1,13 +1,22 @@
 package com.pocketbank.account.domain;
 
+import jakarta.persistence.LockModeType;
 import java.util.Optional;
 import org.springframework.data.jpa.repository.JpaRepository;
+import org.springframework.data.jpa.repository.Lock;
 import org.springframework.data.jpa.repository.Query;
 
 interface AccountRepository extends JpaRepository<AccountEntity, Long> {
 
     Optional<AccountEntity> findByAccountNumber(String accountNumber);
 
+    // PostgreSQL 에는 SELECT ... FOR NO KEY UPDATE 로 나간다(확인: Hibernate 7.4 테스트 SQL 로그). 같은 계좌를 잠그려는
+    // 다른 트랜잭션은 이 트랜잭션이 끝날 때까지 기다렸다가 커밋된 잔액을 읽는다. 원장 INSERT 의 외래 키 검사는 막지 않는다
+    // 잔액을 바꾸는 트랜잭션의 첫 조회로 쓴다. 먼저 락 없이 읽으면 영속성 컨텍스트가 그 오래된 엔티티를 돌려준다
+    // find 와 By 사이의 ForUpdate 는 이름일 뿐 조건이 아니다. 잠그는 건 @Lock 이다
+    @Lock(LockModeType.PESSIMISTIC_WRITE)
+    Optional<AccountEntity> findForUpdateByAccountNumber(String accountNumber);
+
     // nextval 은 PostgreSQL 함수라 JPQL 로 쓸 수 없어 native 쿼리로 실행한다
     @Query(value = "SELECT nextval('account_number_seq')", nativeQuery = true)
     long nextAccountSequence();
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
@@ -39,22 +39,22 @@ public class AccountService {
     // 잔액 변경과 원장 저장을 한 트랜잭션으로 묶는다. 원장 저장이 실패하면 잔액 변경도 롤백된다
     // 트랜잭션이 없으면 조회가 끝난 계좌는 영속성 컨텍스트에서 떨어져 잔액 변경이 저장되지 않고, 이를 save 로 메우면
     // 그 save 가 따로 커밋돼 원장 저장이 실패해도 잔액만 늘어난다 (AccountServiceTest 가 두 경우 모두 확인)
-    // 락 없이 읽으므로 같은 계좌에 동시에 입금하면 한쪽 변경이 사라질 수 있다. 레슨 5 에서 막는다
+    // 잠그고 읽는다. 락 없이 읽으면 동시 입금이 같은 잔액에 더해 한쪽 변경이 사라진다(AccountConcurrencyTest)
     @Transactional
     public AccountResult deposit(String accountNumber, BigDecimal amount) {
         AccountEntity account = accountRepository
-                .findByAccountNumber(accountNumber)
+                .findForUpdateByAccountNumber(accountNumber)
                 .orElseThrow(() -> new BusinessException(ErrorCode.ACCOUNT_NOT_FOUND));
         BigDecimal won = account.deposit(amount);
         journalEntryRepository.save(JournalEntryEntity.deposit(account.getId(), won, Instant.now(clock)));
         return toResult(account);
     }
 
-    // 트랜잭션이 필요한 이유와 락이 없는 문제(레슨 5)는 deposit 과 같다. 동시 출금은 AccountEntity.withdraw 참고
+    // 트랜잭션과 락이 필요한 이유는 deposit 과 같다
     @Transactional
     public AccountResult withdraw(String accountNumber, BigDecimal amount) {
         AccountEntity account = accountRepository
-                .findByAccountNumber(accountNumber)
+                .findForUpdateByAccountNumber(accountNumber)
                 .orElseThrow(() -> new BusinessException(ErrorCode.ACCOUNT_NOT_FOUND));
         BigDecimal won = account.withdraw(amount);
         journalEntryRepository.save(JournalEntryEntity.withdrawal(account.getId(), won, Instant.now(clock)));
```

- `AccountRepository.findForUpdateByAccountNumber`: `@Lock(PESSIMISTIC_WRITE)` + 이름으로 만드는 쿼리 메서드. 처음엔 JPQL(`@Query`)로 썼다가 사용자 결정으로 바꿨다. 두 방식 모두 나가는 SQL(`… where ae1_0.account_number=? for no key update`)과 동시성 테스트 결과가 같았다(직접 확인). `find`와 `By` 사이의 `ForUpdate`는 이름일 뿐 조건이 아니고, 잠그는 건 `@Lock`이다. PostgreSQL에는 `SELECT … FOR NO KEY UPDATE`로 나간다(테스트 SQL 로그에서 17번 확인, `for update`는 0번). 같은 계좌를 잠그려는 다른 트랜잭션을 기다리게 하고, 원장 INSERT의 외래 키 검사는 막지 않는다. 첫 조회로 써야 하는 이유를 주석에 적었다(`lock-first-query`)
- `AccountService.deposit`·`withdraw`: 첫 조회를 락 조회로 바꿨다. 락은 `@Transactional`이 끝날 때 풀린다. 주석은 "레슨 5에서 막는다"를 지우고 짧게 줄였다(락 설명은 저장소 주석 한 곳에)
- `AccountEntity`: 주석만. 락 전이라는 전제 두 줄을 지우거나 "호출하는 쪽이 잠그고 읽는다"로 바꿨다
- `findByAccountNumber`(락 없음)는 운영 코드에서 더 쓰지 않는다. 테스트가 조회용으로 쓴다

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `AccountConcurrencyTest` (새 파일) | 잔액 10,000원에 10,000원 출금 8건을 동시에 → 성공 1건, `INSUFFICIENT_BALANCE` 7건, 다른 예외 없음, 잔액 0, 출금 전표 1개, 대사 일치 |
| | 1,000원 입금 8건을 동시에 → 다른 예외 없음, 잔액 8,000원, 입금 전표 8개, 대사 일치 |
| | 테스트 트랜잭션을 끄고(`NOT_SUPPORTED`) 만든 계좌·원장은 `@AfterEach`에서 지운다. 스레드 수 8은 커넥션 풀(10)보다 적게. 30초 안에 안 끝나면 `shutdownNow`, 클래스 `@Timeout(60)` |

## 검증

- 재현: 락 없이 두 번 돌려 두 번 모두 실패
  - 출금: `expected: 1 but was: 8` (8건 모두 성공)
  - 입금: `expected: "8000" but was: "1000"`
- 수정 후: 동시성 테스트만 세 번 연달아 통과(JPQL 버전), 쿼리 메서드로 바꾼 뒤에도 통과, `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 142개 통과(실패·에러 0). 서브 에이전트 반영 뒤 다시 실행해도 같다
- 나간 SQL: 동시성 테스트 로그에 `for no key update of ae1_0` 17번(준비 입금 1 + 출금 8 + 입금 8), `for update` 0번

### 서브 에이전트 검증

| 구분 | 지적 | 처리 |
|---|---|---|
| must-fix | 없음. 잔액이 바뀌는 경로(입금·출금) 모두 락 조회가 첫 조회, 정문은 전달만, 개설은 영향 없음, 한 트랜잭션에 한 행만 잠가 데드락 없음, 서비스를 락 없는 조회로 되돌리면 테스트가 다시 실패 | — |
| should | 주석의 `SELECT … FOR UPDATE`가 실제 SQL과 다르다. Hibernate 7.4 `PostgreSQLDialect`는 `FOR NO KEY UPDATE`를 쓴다 | SQL 로그로 직접 확인하고 저장소 주석·레슨 문서를 고침. 두 락의 차이를 레슨 문서에 |
| should | 시간 초과 때 `ExecutorService.close()`가 락 대기 중인 작업을 끝없이 기다려 테스트가 멈출 수 있다(`lock_timeout`이 아직 0) | `finally`에서 `shutdownNow`, 클래스 `@Timeout(60)`. 근본 대책은 ② `lock_timeout` |
| should | "테스트 트랜잭션이면 모든 요청이 한 트랜잭션"이라는 주석이 틀리다. 테스트 트랜잭션은 테스트 스레드에만 묶이고, 진짜 문제는 준비 데이터가 커밋되지 않아 다른 스레드에서 안 보이는 것 | 주석·레슨 문서 고침 |
| nit | 풀 크기 주석의 이유가 어긋난다 | "커넥션 대기열이 아니라 DB 행 락에서 경합하게"로 |
| nit | 입금 테스트에 전표 수 확인이 없다 | 입금 전표 8개 확인 추가 |
| nit | 락 설명이 저장소·서비스 두 곳·엔티티에 겹친다 | 서비스 주석을 줄임. 저장소에 첫 조회 함정, 엔티티에 업무 규칙만 |
| nit | 운영 코드에서 안 쓰는 `findByAccountNumber`가 남아 실수로 먼저 부를 위험이 있다 | 그대로. 레슨 7(거래 내역 조회)에서 읽기 전용 조회로 쓸지 그때 정한다 |

## 바뀐 파일

- `src/main/java/com/pocketbank/account/domain/AccountRepository.java`
- `src/main/java/com/pocketbank/account/domain/AccountService.java`
- `src/main/java/com/pocketbank/account/domain/AccountEntity.java` (주석만)
- `src/test/java/com/pocketbank/account/domain/AccountConcurrencyTest.java` (새 파일)
- `ROADMAP.md`, `docs/changes/05-lost-update.md`(새 레슨 문서), `docs/changes/04-withdrawal.md`(진행 줄에 ③-b 커밋), 이 문서

## 남은 작업

- ② 락 대기 상한: PostgreSQL 기본은 락을 무한정 기다린다. `lock_timeout`을 두고 넘으면 "잠시 후 다시 시도" 업무 오류로
- ③ 낙관적 락(`@Version`)과 비교

# 레슨 8a · ④-a 거래 취소 서비스

- 범위: `AccountService.cancel(계좌번호, 원거래번호)`. 원전표 잠금 → 관련 계좌 잠금(계좌번호 순서) → 당일 검사 → 상태·잔액 규칙으로 돈을 되돌림 → 역분개 저장. 동시 취소 테스트와 한도 복원은 ④-b, HTTP는 ⑤
- 상태: 커밋 전
- 사용자 결정(이번 묶음): 이체는 보낸 계좌만 취소 / 취소에도 보통 거래와 같은 상태·잔액 규칙 / 잠금은 원전표 → 계좌번호 순 계좌 / 받은 계좌 사정으로 이체 취소가 거부되면 새 코드 하나(`TRANSFER_CANCEL_REJECTED_BY_RECEIVER`)로
- 파일: 운영 6개(`AccountService`, `AccountRepository`·`JournalEntryRepository` 조회 하나씩, `JournalEntryEntity.requireReversible`, `ErrorCode`, `DailyTransferLimit` 상수 공개 범위), 테스트 3개(새 `AccountCancelTest`, `AppDbRolePrivilegeTest` 한 줄, `JournalEntryRepositoryTest` 허용 목록). 한도를 넘은 이유: 취소 하나에 잠금 조회 두 개(전표·계좌번호)와 오류 코드가 같이 있어야 동작한다. 저장소·상수 변경은 몇 줄씩이다

---

## 설계 선택

1. **문제:** A가 B에게 200원 이체 → 같은 날 A가 취소. 원전표를 잠그지 않으면 동시 취소 2건이 모두 POSTED를 읽고 진행해 마지막에 `reversal_of` UNIQUE 위반(500)이 된다. 계좌를 락 없이 먼저 읽으면 lock-first-query 함정(오래된 엔티티로 잔액을 덮어씀)이 다시 생긴다.
2. **추천(구현, 사용자 결정): 원전표 잠금 → 계좌번호 순 계좌 잠금.**
   - 전표를 잠그는 건 취소뿐이라 다른 거래(계좌만 잠금)와 잠금 순서가 엇갈리지 않는다. 계좌를 같이 쓰는 두 취소도 계좌는 같은 순서로 잠근다.
   - 원장 줄은 계좌를 ID로만 가리킨다. 잠글 순서(계좌번호)를 알려고 **계좌번호만** 읽는다(`findAccountNumberById`, 스칼라 JPQL). 엔티티로 읽으면 잠그기 전 값이 영속성 컨텍스트에 남는다.
   - 역분개 INSERT의 `reversal_of` 외래 키 검사는 원전표에 KEY SHARE를 거는데, 같은 트랜잭션이 쥔 FOR NO KEY UPDATE와 부딪히지 않는다(서브 에이전트 분석, 전표 잠금 SQL 로그는 확인 안 함).
3. **돈을 되돌리는 규칙 하나:** 원거래에서 돈이 들어온 계좌(고객예금 대변 줄)는 `withdraw`, 나간 계좌(차변 줄)는 `deposit`. 입금·출금·이체 모두 이 규칙 하나로 된다. 보통 거래의 상태·잔액 규칙(정지는 나가는 돈만 막음, 해지는 모두 막음)이 그대로 걸린다.
4. **검사 순서:** 거래 있음·요청 계좌 → 이체면 보낸 계좌인가 → 취소할 수 있는 전표인가(역분개 아님, 이미 취소 아님) → *계좌 잠금* → 당일 → 계좌 상태·잔액 → 원전표 REVERSED + 역분개 저장.
   - 원전표만 보면 되는 검사를 계좌 잠금 앞에 둬, 거부될 요청이 계좌 락을 잡지 않는다(서브 에이전트 SHOULD IMPROVE).
   - 당일 검사는 계좌를 잠근 뒤 읽은 시각으로 본다. 락을 기다리는 사이 한국 자정을 넘기면 거부되고, 같은 시각이 역분개 전표에 남는다.
   - **함정(재현):** 처음에는 `reverse()`(원전표를 REVERSED로 바꿈)를 잔액 검사 앞에서 불렀다. 잔액 부족으로 거부돼도 같은 영속성 컨텍스트에 REVERSED가 남아, 테스트 트랜잭션이 이어지자 flush 됐다. 운영에서는 롤백되지만 "검사를 다 끝낸 뒤에 상태를 바꾼다"로 고쳤다(`requireReversible()` 먼저, `reverse()`는 맨 끝).
5. **상대 계좌 오류 숨기기(사용자 결정):** 이체 취소에서 받은 계좌의 잔액 부족·정지는 `TRANSFER_CANCEL_REJECTED_BY_RECEIVER` 하나로 바꾼다. 그대로 내보내면 보낸 사람은 "잔액이 부족합니다"를 자기 계좌 문제로 읽고 상대의 잔액·상태가 새어 나간다. 이체의 `TRANSFER_RECEIVER_CLOSED`와 같은 생각이다.
6. **다른 방식**

| 방식 | 판단 |
|---|---|
| 전표는 락 없이 읽고 계좌만 잠금 | 동시 취소 2건이 모두 POSTED를 보고 진행해 UNIQUE 위반 500. 사용자가 고르지 않음 |
| 받은 계좌 오류를 `TRANSACTION_NOT_CANCELABLE`로 | 코드가 안 늘지만 역분개 재취소·받은 계좌의 취소 시도와 구분이 안 된다 |
| 은행 업무일을 `BankCalendar` 같은 작은 클래스로 | 지금은 `DailyTransferLimit.BANK_ZONE`을 같은 패키지에 열어 함께 쓴다. 업무일 규칙(휴일 등)이 늘면 옮긴다(서브 에이전트 ALTERNATIVE) |
| 요청 계좌가 없을 때 `ACCOUNT_NOT_FOUND` | 다른 API와 맞지만 취소는 "그 계좌의 거래가 아니다"로 보고 `TRANSACTION_NOT_FOUND` 하나로 답한다 |
| 원전표를 잠그지 않고 `reversal_of` UNIQUE 위반을 잡아 `TRANSACTION_ALREADY_CANCELED`로 바꾸기(사용자 질문) | UNIQUE가 돈이 두 번 나가는 건 막는다(뒤 요청은 롤백). 하지만 뒤 요청이 UNIQUE에 닿기 전에 다른 오류로 끝날 수 있다: 1,000원 입금을 동시에 두 번 취소하면 뒤 요청은 잔액 0을 읽고 `INSUFFICIENT_BALANCE`가 된다. 이 프로젝트는 업무 판단을 잠금 안에서 엔티티가 하고(`lock-check-inside-lock`, `balance >= 0` CHECK도 위반을 변환하지 않는다), 제약 위반은 잠금·검사가 빠진 버그 신호라 500 + Sentry로 둔다 |
| 계좌번호 조회 대신 record·interface projection(`Optional<NumberView> findNumberViewById`) | 직접 확인: 셋 다 영속성 컨텍스트에 엔티티를 올리지 않는다(관리 엔티티 0개). 받는 타입이 하나 늘고, 반환 타입을 잘못 바꾸면 조용히 엔티티를 읽는 메서드가 된다. 컬럼 하나라는 게 쿼리에 보이는 `@Query` 유지 |
| 모든 잠금을 계좌 id 순서로 | 이체는 요청에 계좌번호만 있어(잠그기 전에 id 모름) 번호 순서로 잠근다. 취소만 id 순서로 잠그면 두 순서가 섞이고, 동시 개설에서 번호(시퀀스)와 id(INSERT 순서)가 엇갈려 데드락이 난다. 두 기능이 다른 키(이체: 번호, 취소: 원장 줄의 id)를 들고 시작해 어느 쪽이든 조회가 한 번 필요하다 |
| 원장 줄에 계좌번호도 저장 | 조회가 없어지고 계좌번호는 바뀌지 않지만, 같은 정보를 두 곳에 두고 원장에 고객 식별 정보가 늘어난다 |

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountRepository.java b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountRepository.java
index 47bede1..6f5a670 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountRepository.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountRepository.java
@@ -18,6 +18,12 @@ interface AccountRepository extends JpaRepository<AccountEntity, Long> {
     @Lock(LockModeType.PESSIMISTIC_WRITE)
     Optional<AccountEntity> findForUpdateByAccountNumber(String accountNumber);
 
+    // 계좌번호만 읽는다. 엔티티로 읽으면 잠그기 전 값이 영속성 컨텍스트에 남아 뒤의 잠금 조회가 그 오래된 엔티티를 돌려준다
+    // (위 findForUpdateByAccountNumber 의 함정). 취소가 원장 줄의 계좌 id 로 잠글 순서(계좌번호)를 정할 때 쓴다
+    // 함정: @Query 없이 이름만 두면 find 와 By 사이(AccountNumber)는 무시되고 엔티티 전체를 읽는다(확인: ClassCastException)
+    @Query("SELECT a.accountNumber FROM AccountEntity a WHERE a.id = :id")
+    Optional<String> findAccountNumberById(long id);
+
     // nextval 은 PostgreSQL 함수라 JPQL 로 쓸 수 없어 native 쿼리로 실행한다
     @Query(value = "SELECT nextval('account_number_seq')", nativeQuery = true)
     long nextAccountSequence();
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
index c63570b..62bcb35 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
@@ -1,11 +1,19 @@
 package com.pocketbank.account.domain;
 
 import com.pocketbank.account.AccountResult;
+import com.pocketbank.account.domain.JournalEntryEntity.EntryType;
+import com.pocketbank.account.domain.JournalLineEntity.LedgerAccount;
+import com.pocketbank.account.domain.JournalLineEntity.Side;
 import com.pocketbank.shared.BusinessException;
 import com.pocketbank.shared.ErrorCode;
 import java.math.BigDecimal;
 import java.time.Clock;
 import java.time.Instant;
+import java.time.LocalDate;
+import java.util.HashMap;
+import java.util.Map;
+import java.util.SortedMap;
+import java.util.TreeMap;
 import org.springframework.stereotype.Service;
 import org.springframework.transaction.annotation.Transactional;
 
@@ -92,6 +100,85 @@ public class AccountService {
         return toResult(sender);
     }
 
+    // 거래 취소(사용자 결정): 한국 날짜로 당일만, 전액. 이체는 보낸 계좌만 취소한다(받은 쪽이 되돌리면 남이 보낸 돈을 돌려보내는 일이 된다)
+    // 잠금 순서: 원전표 → 관련 계좌(계좌번호 순서, transfer 와 같다). 이체 취소는 상대 계좌를 원전표에서 알아야 해 전표를 먼저 잠근다
+    // 동시 취소는 원전표 잠금에서 줄을 서고, 뒤 요청은 REVERSED 를 읽어 거부된다. 전표를 잠그는 건 취소뿐이라 다른 거래와
+    // 잠금 순서가 엇갈리지 않는다
+    @Transactional
+    public AccountResult cancel(String accountNumber, long transactionId) {
+        JournalEntryEntity original = journalEntryRepository
+                .findForUpdateById(transactionId)
+                .orElseThrow(() -> new BusinessException(ErrorCode.TRANSACTION_NOT_FOUND));
+        SortedMap<String, JournalLineEntity> customerLines = customerLinesByAccountNumber(original);
+        JournalLineEntity requesterLine = customerLines.get(accountNumber);
+        if (requesterLine == null) {
+            throw new BusinessException(ErrorCode.TRANSACTION_NOT_FOUND);
+        }
+        if (original.getEntryType() == EntryType.TRANSFER && requesterLine.getSide() == Side.CREDIT) {
+            throw new BusinessException(ErrorCode.TRANSACTION_NOT_CANCELABLE);
+        }
+        // 원전표만 보면 되는 검사는 계좌를 잠그기 전에 한다. 거부될 요청이 계좌 락을 잡고 다른 거래를 기다리게 하지 않는다
+        // 원전표 상태는 맨 끝 reverse() 에서 바꾼다(이유: JournalEntryEntity.requireReversible)
+        original.requireReversible();
+        Map<String, AccountEntity> accounts = new HashMap<>();
+        for (String number : customerLines.keySet()) { // 계좌번호 순서(transfer 와 같다)
+            accounts.put(number, lockAccount(number));
+        }
+        // 계좌를 잠근 뒤 읽은 시각으로 기간을 보고 역분개 전표에도 쓴다. 락을 기다리는 사이 한국 자정을 넘기면 거부된다
+        Instant postedAt = Instant.now(clock);
+        requireSameBankDay(original.getPostedAt(), postedAt);
+        // 원거래에서 돈이 들어온 계좌(대변 줄)는 그만큼 내보내고, 나간 계좌(차변 줄)는 돌려받는다. 보통 출금·입금과 같은 상태·잔액 규칙이다
+        // 내보내는 쪽을 먼저 한다. 어느 쪽이 실패해도 트랜잭션이 롤백된다. 순서는 어떤 오류를 먼저 알리는지만 정한다
+        for (Map.Entry<String, JournalLineEntity> entry : customerLines.entrySet()) {
+            if (entry.getValue().getSide() == Side.CREDIT) {
+                boolean counterparty = !entry.getKey().equals(accountNumber);
+                takeBack(accounts.get(entry.getKey()), entry.getValue().getAmount(), counterparty);
+            }
+        }
+        for (Map.Entry<String, JournalLineEntity> entry : customerLines.entrySet()) {
+            if (entry.getValue().getSide() == Side.DEBIT) {
+                accounts.get(entry.getKey()).deposit(entry.getValue().getAmount());
+            }
+        }
+        journalEntryRepository.save(original.reverse(postedAt));
+        return toResult(accounts.get(accountNumber));
+    }
+
+    // 원장 줄에는 계좌 id 만 있어(JournalLineEntity) 잠글 순서를 정하려고 계좌번호만 따로 읽는다
+    private SortedMap<String, JournalLineEntity> customerLinesByAccountNumber(JournalEntryEntity entry) {
+        SortedMap<String, JournalLineEntity> lines = new TreeMap<>();
+        for (JournalLineEntity line : entry.getLines()) {
+            if (line.getLedgerAccount() != LedgerAccount.CUSTOMER_DEPOSIT) {
+                continue;
+            }
+            String number = accountRepository
+                    .findAccountNumberById(line.getAccountId())
+                    .orElseThrow(() -> new IllegalStateException("ledger line points to a missing account"));
+            lines.put(number, line);
+        }
+        return lines;
+    }
+
+    // 상대 계좌(이체 취소의 받은 계좌)가 거부하면 코드 하나로 바꾼다(사용자 결정). 원래 오류(잔액 부족, 정지)를 그대로 내보내면
+    // 보낸 사람이 자기 계좌 문제로 읽고, 상대 계좌의 잔액·상태가 새어 나간다
+    private static void takeBack(AccountEntity account, BigDecimal amount, boolean counterparty) {
+        try {
+            account.withdraw(amount);
+        } catch (BusinessException rejected) {
+            if (!counterparty) {
+                throw rejected;
+            }
+            throw new BusinessException(ErrorCode.TRANSFER_CANCEL_REJECTED_BY_RECEIVER);
+        }
+    }
+
+    private static void requireSameBankDay(Instant originalPostedAt, Instant now) {
+        if (!LocalDate.ofInstant(originalPostedAt, DailyTransferLimit.BANK_ZONE)
+                .equals(LocalDate.ofInstant(now, DailyTransferLimit.BANK_ZONE))) {
+            throw new BusinessException(ErrorCode.CANCEL_PERIOD_EXPIRED);
+        }
+    }
+
     // 상태 변경도 입금·출금과 같은 계좌 행 락을 잡는다(사용자 결정). 락 없이 읽으면 해지가 잔액 0 을 읽은 뒤 들어온 입금을
     // 옛 잔액(0)으로 덮어써 입금이 사라진다. Hibernate 는 바뀐 필드만이 아니라 모든 컬럼을 UPDATE 하기 때문이다
     // 원장 줄만 남고 잔액 0 + CLOSED 라 V9 제약에도 걸리지 않는다
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/DailyTransferLimit.java b/hyunsu/src/main/java/com/pocketbank/account/domain/DailyTransferLimit.java
index 5783551..728759a 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/DailyTransferLimit.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/DailyTransferLimit.java
@@ -22,7 +22,8 @@ import org.springframework.stereotype.Component;
 @EnableConfigurationProperties(TransferLimitProperties.class)
 class DailyTransferLimit {
 
-    private static final ZoneId BANK_ZONE = ZoneId.of("Asia/Seoul");
+    // 은행 업무 날짜(한국). 거래 취소 기간(당일)도 이 날짜로 본다
+    static final ZoneId BANK_ZONE = ZoneId.of("Asia/Seoul");
     private static final QJournalLineEntity line = QJournalLineEntity.journalLineEntity;
     private static final QJournalEntryEntity entry = QJournalEntryEntity.journalEntryEntity;
 
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java b/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
index 4dc8d02..db550ad 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
@@ -144,15 +144,7 @@ class JournalEntryEntity {
     // 동시 취소는 호출하는 쪽이 원전표를 잠그고 부른다. 놓쳐도 reversal_of UNIQUE(V10)가 두 번째 역분개를 막는다
     // 취소 가능 기간(당일)과 잔액 확인은 계좌·시계를 아는 서비스가 한다
     JournalEntryEntity reverse(Instant postedAt) {
-        if (id == null) {
-            throw new IllegalStateException("entry must be saved before reversal");
-        }
-        if (entryType == EntryType.REVERSAL) {
-            throw new BusinessException(ErrorCode.TRANSACTION_NOT_CANCELABLE);
-        }
-        if (status == Status.REVERSED) {
-            throw new BusinessException(ErrorCode.TRANSACTION_ALREADY_CANCELED);
-        }
+        requireReversible();
         List<Line> reversed = lines.stream()
                 .map(line -> new Line(
                         line.getLedgerAccount(),
@@ -166,6 +158,19 @@ class JournalEntryEntity {
         return reversal;
     }
 
+    // 취소 서비스가 잔액을 바꾸기 전에 먼저 부른다. reverse() 는 상태를 바꾸므로 다른 검사가 모두 끝난 뒤에 부른다
+    void requireReversible() {
+        if (id == null) {
+            throw new IllegalStateException("entry must be saved before reversal");
+        }
+        if (entryType == EntryType.REVERSAL) {
+            throw new BusinessException(ErrorCode.TRANSACTION_NOT_CANCELABLE);
+        }
+        if (status == Status.REVERSED) {
+            throw new BusinessException(ErrorCode.TRANSACTION_ALREADY_CANCELED);
+        }
+    }
+
     Long getId() {
         return id;
     }
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryRepository.java b/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryRepository.java
index 7574ea1..6ec7b4c 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryRepository.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryRepository.java
@@ -1,6 +1,8 @@
 package com.pocketbank.account.domain;
 
+import jakarta.persistence.LockModeType;
 import java.util.Optional;
+import org.springframework.data.jpa.repository.Lock;
 import org.springframework.data.repository.Repository;
 
 // JpaRepository 대신 Repository 를 상속해 필요한 메서드만 연다. JpaRepository 는 delete·deleteAll 을 함께 열어
@@ -10,4 +12,9 @@ interface JournalEntryRepository extends Repository<JournalEntryEntity, Long> {
     JournalEntryEntity save(JournalEntryEntity entry);
 
     Optional<JournalEntryEntity> findById(Long id);
+
+    // 취소할 원전표를 잠근다. 같은 거래를 동시에 취소하면 뒤 요청이 여기서 기다렸다가 커밋된 상태(REVERSED)를 읽는다
+    // 앱 계정은 전표의 status 만 UPDATE 할 수 있는데, 잠금은 이 컬럼 UPDATE 권한으로 된다(확인: AppDbRolePrivilegeTest)
+    @Lock(LockModeType.PESSIMISTIC_WRITE)
+    Optional<JournalEntryEntity> findForUpdateById(Long id);
 }
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java b/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
index ecb836d..395d079 100644
--- a/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
@@ -12,6 +12,8 @@ public enum ErrorCode {
     INVALID_CURSOR(HttpStatus.BAD_REQUEST, "거래 내역을 처음부터 다시 조회해 주세요"),
     SAME_ACCOUNT_TRANSFER(HttpStatus.BAD_REQUEST, "같은 계좌로는 이체할 수 없습니다"),
     ACCOUNT_NOT_FOUND(HttpStatus.NOT_FOUND, "계좌를 찾을 수 없습니다"),
+    // 다른 계좌의 거래도 이 코드다. 남의 거래가 있는지 알려 주지 않는다
+    TRANSACTION_NOT_FOUND(HttpStatus.NOT_FOUND, "거래를 찾을 수 없습니다"),
     // 아래 둘은 금액 자체는 맞지만 지금 계좌 상태로는 처리할 수 없다. 형식 오류(400)와 나눠 422 로 둔다
     BALANCE_LIMIT_EXCEEDED(HttpStatus.UNPROCESSABLE_CONTENT, "잔액 한도를 넘어 입금할 수 없습니다"),
     INSUFFICIENT_BALANCE(HttpStatus.UNPROCESSABLE_CONTENT, "잔액이 부족합니다"),
@@ -27,6 +29,10 @@ public enum ErrorCode {
     // 거래 취소. 422 인 이유는 INVALID_STATUS_TRANSITION 과 같다
     TRANSACTION_ALREADY_CANCELED(HttpStatus.UNPROCESSABLE_CONTENT, "이미 취소된 거래입니다"),
     TRANSACTION_NOT_CANCELABLE(HttpStatus.UNPROCESSABLE_CONTENT, "취소할 수 없는 거래입니다"),
+    // 한국 날짜로 거래한 날만 취소할 수 있다(사용자 결정)
+    CANCEL_PERIOD_EXPIRED(HttpStatus.UNPROCESSABLE_CONTENT, "거래한 날에만 취소할 수 있습니다"),
+    // 이체 취소가 받은 계좌 때문에(잔액 부족, 정지·해지) 거부됐다. 이유를 나누지 않는다. 상대 계좌의 잔액·상태가 새어 나간다
+    TRANSFER_CANCEL_REJECTED_BY_RECEIVER(HttpStatus.UNPROCESSABLE_CONTENT, "받은 계좌 사정으로 이체를 취소할 수 없습니다"),
     // 같은 계좌의 다른 거래와 겹쳐 처리하지 못했다. 요청 하나가 트랜잭션 하나라 롤백이 보장돼 다시 보내도 된다
     // 여러 트랜잭션으로 나뉘는 흐름(지급 보류 → 송금 등)에서는 앞 단계가 커밋됐을 수 있어 이 코드로 재시도를 안내하지 않는다
     CONCURRENT_TRANSACTION(HttpStatus.CONFLICT, "처리 중인 다른 거래가 있습니다. 잠시 후 다시 시도해 주세요"),
```

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `AccountCancelTest` (새) | 입금 취소(잔액·원전표 REVERSED·역분개 줄·대사) / 출금 취소(결과·잔액·대사) / 이체 취소(양쪽 잔액·대사) / 받은 계좌는 취소 못 함 / 받은 계좌가 돈을 썼거나 정지면 `TRANSFER_CANCEL_REJECTED_BY_RECEIVER`, 두 잔액 그대로 / 해지 계좌의 출금 취소 → `ACCOUNT_CLOSED` / 남의 거래·없는 거래 → `TRANSACTION_NOT_FOUND` / 한국 날짜가 바뀌면 `CANCEL_PERIOD_EXPIRED`, UTC 날짜가 달라도 한국 날짜가 같으면 됨 / 입금된 돈을 썼으면 `INSUFFICIENT_BALANCE`, 원전표 POSTED 그대로 / 정지 계좌의 입금 취소 → `ACCOUNT_SUSPENDED` / 이미 취소·역분개 재취소. `AccountServiceTest`가 700줄을 넘어 따로 뒀다(같은 시계 구성, 스파이 빈이 없어 컨텍스트는 하나 늘었다) |
| `AppDbRolePrivilegeTest` | 앱 계정이 전표를 `FOR NO KEY UPDATE`로 잠글 수 있다 |
| `JournalEntryRepositoryTest` | 원장 저장소 허용 메서드에 `findForUpdateById` |

## 검증

- **재현 → 수정:**
  - 취소 테스트 10개를 먼저 써 컴파일 실패 → 구현 → 1개 실패(잔액 부족으로 거부됐는데 원전표가 REVERSED) → 상태 변경을 맨 끝으로 → 통과
  - 원장 저장소 허용 목록 테스트가 새 잠금 조회를 잡음 → 의도한 추가라 목록에 넣음
  - 받은 계좌 사정 테스트 2개: `INSUFFICIENT_BALANCE`·`ACCOUNT_SUSPENDED`가 그대로 나감 → 새 코드로 바꿈 → 통과
- **변이:** 받은 계좌 검사 제거 → 1개 실패 / 당일을 UTC 날짜로 → 2개 실패 → 둘 다 되돌림
- **`./gradlew check --rerun-tasks`:** 종료 코드 0, 테스트 331개 통과

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음 | — |
| SHOULD IMPROVE | 원전표만 보면 되는 검사(취소 가능·이미 취소)가 계좌 잠금 뒤에 있다 | 잠금 앞으로. 당일 검사는 잠금 뒤 시각을 써야 해 그대로 |
| SHOULD IMPROVE | 이체 취소에서 받은 계좌 오류가 보낸 사람에게 그대로 나가 상대 잔액·상태가 샌다 | 사용자 결정: 새 코드 |
| SHOULD IMPROVE | `TreeMap` 복사·`accounts`가 순서를 정하는 것처럼 읽히는 주석, `List.of(CREDIT, DEBIT)` 안의 중첩 forEach, "아무 계좌도 바뀌지 않고" 주석이 부정확 | `SortedMap` 반환, 반복문 둘로, 주석을 "실패하면 롤백, 순서는 오류를 먼저 알리는 순서만" |
| SHOULD IMPROVE | 앱 계정이 전표를 잠글 수 있는지 테스트 없음 | `AppDbRolePrivilegeTest`에 추가 |
| SHOULD IMPROVE | 빠진 테스트(해지 계좌 출금 취소, 받은 계좌가 돈을 쓴 이체 취소, 출금 취소 결과) | 추가 |
| ALTERNATIVE | `BankCalendar`, 요청 계좌 없음 코드 | 위 표 |
| DEFER | 한도 집계에서 취소된 이체 빼기, 같은 거래 동시 취소 테스트 | ④-b |
| KEEP | 데드락 분석, lock-first-query(계좌번호만 읽기), 돈 이동 방향, `reverse()` 안의 `requireReversible()` 재호출(방어) | — |
| KEEP | 원장 줄이 계좌를 `Long accountId`로만 가진다(레슨 3 결정) | 원전표를 잠그고 줄을 읽어도 계좌 엔티티가 영속성 컨텍스트에 올라가지 않아 lock-first-query 함정이 없다 |

**두 방어선의 역할(사용자 질문 정리):** "한 거래는 한 번만 역분개"는 DB(UNIQUE, 트리거)가 강제하고 원전표 잠금은 그걸 422 업무 오류로 바꿔 준다. "잔액 = 원장 합계"는 여러 테이블 집계라 제약으로 표현할 수 없어, 잠금 순서(데드락 방지)와 "잠그기 전에 계좌 엔티티를 읽지 않는다"(덮어쓰기 방지)로 예방하고 대사로 발견한다. 계좌번호 조회는 앞의 것을 지키는 데 필요한 정보를 얻는 수단이다

## 바뀐 파일

```
 M src/main/java/com/pocketbank/account/domain/AccountRepository.java
 M src/main/java/com/pocketbank/account/domain/AccountService.java
 M src/main/java/com/pocketbank/account/domain/DailyTransferLimit.java
 M src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
 M src/main/java/com/pocketbank/account/domain/JournalEntryRepository.java
 M src/main/java/com/pocketbank/shared/ErrorCode.java
 M src/test/java/com/pocketbank/account/AppDbRolePrivilegeTest.java
 M src/test/java/com/pocketbank/account/domain/JournalEntryRepositoryTest.java
?? src/test/java/com/pocketbank/account/domain/AccountCancelTest.java
 M ROADMAP.md
 M docs/changes/08a-reversal.md
?? docs/changes/08a-reversal-6.md
```

## 남은 작업

④-b 같은 거래 동시 취소(2건 중 1건, 잠금 없으면 `INSUFFICIENT_BALANCE`가 나는 재현 포함), 이체 취소와 받은 계좌 입금 동시(계좌 엔티티를 잠그기 전에 읽으면 입금이 사라지는 재현), 이체 취소 시 한도 복원(한도 집계에 `status = POSTED`) → ⑤ 취소 HTTP API(원거래번호를 밖에 어떻게 보일지)

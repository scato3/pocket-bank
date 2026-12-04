# 레슨 11b · ③-a 전표에 회계일 넣기

- 범위: 전표 엔티티에 회계일을 매핑하고, 돈 거래(입금·출금·이체·취소)가 현재 영업일을 공유 잠금으로 읽어 넣는다. DB 기본값 제거와 SQL로 전표를 넣는 테스트 정리는 ③-b
- 상태: 커밋 전
- 사용자 결정: Java가 `FOR SHARE`로 읽어 명시적으로 넣는다(②에서 정함). 역분개는 취소한 때의 영업일 장부에 들어간다. DB 기본값은 ③-b에서 지운다(V12 `public_id`와 달리 시점이 중요한 값이라)

---

## 무엇을 막나

| 상황 | 전(DB 기본값, 잠금 없음) | 지금 |
|---|---|---|
| 23:59:59에 입금, 자정 전환이 그 사이 커밋 | 입금 전표가 전환 뒤에 커밋돼 이미 넘어간 영업일 장부에 늦게 들어간다 | 입금 거래가 커밋할 때까지 전환 UPDATE가 기다린다 |
| 회계일을 빠뜨린 코드 | DB 기본값이 조용히 채운다 | 엔티티가 거부(`IllegalArgumentException`). ③-b 뒤에는 DB도 NOT NULL로 거부 |

## 운영 코드 diff

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
index 0ebf9f6..98b2352 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
@@ -31,6 +31,7 @@ public class AccountService {
     private final JournalEntryRepository journalEntryRepository;
     private final DailyTransferLimit dailyTransferLimit;
     private final IdempotencyStore idempotencyStore;
+    private final BusinessCalendar businessCalendar;
     private final Clock clock;
 
     public AccountService(
@@ -38,11 +39,13 @@ public class AccountService {
             JournalEntryRepository journalEntryRepository,
             DailyTransferLimit dailyTransferLimit,
             IdempotencyStore idempotencyStore,
+            BusinessCalendar businessCalendar,
             Clock clock) {
         this.accountRepository = accountRepository;
         this.journalEntryRepository = journalEntryRepository;
         this.dailyTransferLimit = dailyTransferLimit;
         this.idempotencyStore = idempotencyStore;
+        this.businessCalendar = businessCalendar;
         this.clock = clock;
     }
 
@@ -126,16 +129,18 @@ public class AccountService {
     private TransactionResult performDeposit(String accountNumber, BigDecimal amount) {
         AccountEntity account = lockAccount(accountNumber);
         BigDecimal won = account.deposit(amount);
-        JournalEntryEntity entry =
-                journalEntryRepository.save(JournalEntryEntity.deposit(account.getId(), won, Instant.now(clock)));
+        LocalDate accountingDate = businessCalendar.lockCurrentBusinessDate();
+        JournalEntryEntity entry = journalEntryRepository.save(
+                JournalEntryEntity.deposit(account.getId(), won, Instant.now(clock), accountingDate));
         return toTransactionResult(entry, null, account);
     }
 
     private TransactionResult performWithdrawal(String accountNumber, BigDecimal amount) {
         AccountEntity account = lockAccount(accountNumber);
         BigDecimal won = account.withdraw(amount);
-        JournalEntryEntity entry =
-                journalEntryRepository.save(JournalEntryEntity.withdrawal(account.getId(), won, Instant.now(clock)));
+        LocalDate accountingDate = businessCalendar.lockCurrentBusinessDate();
+        JournalEntryEntity entry = journalEntryRepository.save(
+                JournalEntryEntity.withdrawal(account.getId(), won, Instant.now(clock), accountingDate));
         return toTransactionResult(entry, null, account);
     }
 
@@ -159,8 +164,9 @@ public class AccountService {
         // 한도는 보내는 계좌를 잠근 뒤 센다. 락 전에 세면 동시 이체가 같은 "오늘 보낸 합계"를 읽어 한도를 넘는다
         dailyTransferLimit.check(sender.getId(), won, postedAt);
         receiver.deposit(won);
+        LocalDate accountingDate = businessCalendar.lockCurrentBusinessDate();
         JournalEntryEntity entry = journalEntryRepository.save(
-                JournalEntryEntity.transfer(sender.getId(), receiver.getId(), won, postedAt));
+                JournalEntryEntity.transfer(sender.getId(), receiver.getId(), won, postedAt, accountingDate));
         return toTransactionResult(entry, null, sender);
     }
 
@@ -199,7 +205,8 @@ public class AccountService {
                 accounts.get(entry.getKey()).deposit(entry.getValue().getAmount());
             }
         }
-        JournalEntryEntity reversal = journalEntryRepository.save(original.reverse(postedAt));
+        LocalDate accountingDate = businessCalendar.lockCurrentBusinessDate();
+        JournalEntryEntity reversal = journalEntryRepository.save(original.reverse(postedAt, accountingDate));
         return toTransactionResult(reversal, original.getPublicId(), accounts.get(accountNumber));
     }
 
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/BusinessCalendar.java b/hyunsu/src/main/java/com/pocketbank/account/domain/BusinessCalendar.java
index 2b4614a..76b1aca 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/BusinessCalendar.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/BusinessCalendar.java
@@ -18,6 +18,7 @@ class BusinessCalendar {
     // 전표의 회계일. 호출한 트랜잭션이 끝날 때까지 공유 잠금을 쥔다
     // 함정: 잠금 없이 읽으면 자정 직전에 읽은 거래가 전환 뒤에 커밋돼, 이미 넘어간 영업일 장부에 늦게 들어간다
     // 공유 잠금끼리는 막지 않아 거래끼리는 줄 서지 않고, 전환 UPDATE 만 진행 중인 거래를 기다린다
+    // 전표를 만들기 직전, 잠금·검사가 끝난 뒤에 부른다. 앞에서 부르면 계좌 잠금을 기다리는 동안에도 쥐어 전환이 더 기다린다
     LocalDate lockCurrentBusinessDate() {
         return jdbcClient
                 .sql("SELECT business_date FROM business_day FOR SHARE")
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java b/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
index baea1da..4323c32 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
@@ -17,6 +17,7 @@ import jakarta.persistence.OrderBy;
 import jakarta.persistence.Table;
 import java.math.BigDecimal;
 import java.time.Instant;
+import java.time.LocalDate;
 import java.time.temporal.ChronoUnit;
 import java.util.ArrayList;
 import java.util.List;
@@ -43,6 +44,10 @@ class JournalEntryEntity {
     @Column(name = "posted_at", nullable = false, updatable = false)
     private Instant postedAt;
 
+    // 어느 영업일 장부에 들어가는가. 거래 시각의 달력 날짜와 다르다(휴일 거래는 다음 영업일)
+    @Column(name = "accounting_date", nullable = false, updatable = false)
+    private LocalDate accountingDate;
+
     @Enumerated(EnumType.STRING)
     @Column(name = "status", nullable = false, length = 20)
     private Status status;
@@ -60,27 +65,31 @@ class JournalEntryEntity {
     protected JournalEntryEntity() {}
 
     // 고객이 맡긴 돈은 은행이 돌려줘야 할 부채라 대변 고객예금, 들어온 현금은 자산이라 차변
-    static JournalEntryEntity deposit(long accountId, BigDecimal amount, Instant postedAt) {
+    static JournalEntryEntity deposit(long accountId, BigDecimal amount, Instant postedAt, LocalDate accountingDate) {
         return of(
                 EntryType.DEPOSIT,
                 postedAt,
+                accountingDate,
                 List.of(
                         new Line(LedgerAccount.CASH, null, Side.DEBIT, amount),
                         new Line(LedgerAccount.CUSTOMER_DEPOSIT, accountId, Side.CREDIT, amount)));
     }
 
     // 입금의 반대 방향: 은행이 돌려줄 부채(고객예금)가 줄어 차변, 나간 현금은 자산 감소라 대변
-    static JournalEntryEntity withdrawal(long accountId, BigDecimal amount, Instant postedAt) {
+    static JournalEntryEntity withdrawal(
+            long accountId, BigDecimal amount, Instant postedAt, LocalDate accountingDate) {
         return of(
                 EntryType.WITHDRAWAL,
                 postedAt,
+                accountingDate,
                 List.of(
                         new Line(LedgerAccount.CUSTOMER_DEPOSIT, accountId, Side.DEBIT, amount),
                         new Line(LedgerAccount.CASH, null, Side.CREDIT, amount)));
     }
 
     // 은행 안에서 돈이 옮겨 갈 뿐이라 현금 줄이 없다. 보내는 고객예금(부채)이 줄어 차변, 받는 고객예금이 늘어 대변
-    static JournalEntryEntity transfer(long fromAccountId, long toAccountId, BigDecimal amount, Instant postedAt) {
+    static JournalEntryEntity transfer(
+            long fromAccountId, long toAccountId, BigDecimal amount, Instant postedAt, LocalDate accountingDate) {
         // 같은 계좌면 차대는 맞지만 아무 일도 없는 전표가 남는다
         if (fromAccountId == toAccountId) {
             throw new IllegalArgumentException("transfer accounts must differ");
@@ -88,30 +97,36 @@ class JournalEntryEntity {
         return of(
                 EntryType.TRANSFER,
                 postedAt,
+                accountingDate,
                 List.of(
                         new Line(LedgerAccount.CUSTOMER_DEPOSIT, fromAccountId, Side.DEBIT, amount),
                         new Line(LedgerAccount.CUSTOMER_DEPOSIT, toAccountId, Side.CREDIT, amount)));
     }
 
     // 역분개는 reverse() 로만 만든다. 여기서 만들면 원전표 번호가 없어 ck_journal_entries_reversal_of 에 걸린다
-    static JournalEntryEntity of(EntryType entryType, Instant postedAt, List<Line> lines) {
+    static JournalEntryEntity of(EntryType entryType, Instant postedAt, LocalDate accountingDate, List<Line> lines) {
         if (entryType == EntryType.REVERSAL) {
             throw new IllegalArgumentException("reversal entries are created by reverse()");
         }
-        return create(entryType, postedAt, lines);
+        return create(entryType, postedAt, accountingDate, lines);
     }
 
-    private static JournalEntryEntity create(EntryType entryType, Instant postedAt, List<Line> lines) {
+    private static JournalEntryEntity create(
+            EntryType entryType, Instant postedAt, LocalDate accountingDate, List<Line> lines) {
         if (entryType == null) {
             throw new IllegalArgumentException("entryType must not be null");
         }
         if (postedAt == null) {
             throw new IllegalArgumentException("postedAt must not be null");
         }
+        if (accountingDate == null) {
+            throw new IllegalArgumentException("accountingDate must not be null");
+        }
         requireBalanced(lines);
         JournalEntryEntity entry = new JournalEntryEntity();
         entry.entryType = entryType;
         entry.postedAt = postedAt.truncatedTo(ChronoUnit.MICROS); // 이유는 AccountEntity.open 과 같다
+        entry.accountingDate = accountingDate;
         entry.status = Status.POSTED;
         entry.publicId = UUID.randomUUID();
         for (Line line : lines) {
@@ -145,7 +160,8 @@ class JournalEntryEntity {
 
     // 이 전표를 취소됨으로 바꾸고 차대를 뒤집은 역분개 전표(전액)를 돌려준다
     // 동시 취소는 호출하는 쪽이 원전표를 잠그고 부른다. 놓쳐도 reversal_of UNIQUE 가 두 번째 역분개를 막는다
-    JournalEntryEntity reverse(Instant postedAt) {
+    // 역분개는 취소한 날의 영업일 장부에 들어간다(원거래의 회계일이 아니다)
+    JournalEntryEntity reverse(Instant postedAt, LocalDate accountingDate) {
         requireReversible();
         List<Line> reversed = lines.stream()
                 .map(line -> new Line(
@@ -154,7 +170,7 @@ class JournalEntryEntity {
                         line.getSide().opposite(),
                         line.getAmount()))
                 .toList();
-        JournalEntryEntity reversal = create(EntryType.REVERSAL, postedAt, reversed);
+        JournalEntryEntity reversal = create(EntryType.REVERSAL, postedAt, accountingDate, reversed);
         reversal.reversalOf = id;
         status = Status.REVERSED;
         return reversal;
@@ -185,6 +201,10 @@ class JournalEntryEntity {
         return postedAt;
     }
 
+    LocalDate getAccountingDate() {
+        return accountingDate;
+    }
+
     UUID getPublicId() {
         return publicId;
     }
```

- 영업일은 네 경로 모두 **잠금·검사가 끝난 뒤, 전표를 만들기 직전**에 읽는다. 공유 잠금은 커밋까지 쥐므로, 앞에서 읽으면 계좌 잠금을 기다리는 동안에도 쥐어 전환이 더 기다린다. 거부되는 요청은 영업일 잠금을 잡지 않는다
- 호출하는 줄에 `lockCurrentBusinessDate()`가 그대로 보이게 했다. "값만 읽는 getter"처럼 보이는 래퍼를 두지 않는다
- 엔티티 `accounting_date`는 `updatable = false`다. 빠지면 취소(status UPDATE) 때 이 컬럼이 UPDATE에 섞여 앱 계정 컬럼 권한·원장 추가 전용 트리거에 걸린다
- 멱등 재요청은 저장된 결과만 돌려주고 영업일을 읽지 않는다(전표를 만들지 않는다)
- 거래 시각(`posted_at`)과 회계일은 다른 축이다. 금요일 23:59:59.9에 시작해 전환을 기다린 거래는 "posted_at 금요일 + 회계일 월요일"이 된다. 대사·조회가 `posted_at` 범위로 회계일을 짐작하면 안 된다. 이체 한도는 달력 날짜 기준 그대로다

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `BusinessCalendarTest` | 입금 거래가 커밋되기 전에는 영업일 전환 UPDATE가 기다린다(실제 커밋 + 정리) |
| `AccountServiceTest` | 거래 전표의 회계일 = 현재 영업일(2000-01-04로 바꿔 확인). `BusinessCalendar` 빈 등록 |
| `AccountCancelTest` | 역분개는 취소한 때의 영업일, 원전표 회계일은 그대로. `BusinessCalendar` 빈 등록 |
| `JournalEntryEntityTest` | 팩토리·`reverse`에 회계일 인자. 회계일 없으면 거부, 역분개가 받은 날짜를 쓰고 원전표는 그대로 |
| `JournalEntryRepositoryTest` | 인자 추가, 저장 후 다시 읽은 회계일 확인 |
| `JournalCommitTest`, `TransactionHistoryQueryTest` | 인자 추가만 |

## 재현 → 수정

| 테스트 | 수정 전 | 수정 후 |
|---|---|---|
| `입금_거래가_커밋되기_전에는_영업일_전환이_기다린다` | 실패(`ConditionTimeoutException`: DB 기본값은 잠그지 않아 전환이 기다리지 않음) | 통과 |
| 변이: 역분개에 원전표 회계일을 넘김 | — | `AccountCancelTest` 1개 실패 |

`거래_전표의_회계일은_현재_영업일이다`(AccountServiceTest)는 **재현 테스트가 아니다**. V16의 DB 기본값도 같은 트랜잭션의 UPDATE를 읽어 같은 날짜를 넣어, 이 묶음 전 코드에서도 통과한다. ③-b에서 기본값을 지운 뒤 Java가 값을 넣는지 지키는 회귀 테스트가 된다.

## 검증

- `./gradlew check` 종료 코드 0, 테스트 489개 통과
- 서브 에이전트 리뷰(읽기 전용)
  - MUST FIX: 없음
  - SHOULD IMPROVE(모두 반영)
    - `accountingDate()` 래퍼는 이름이 getter 같은데 커밋까지 가는 잠금을 잡고, "마지막에 읽기"가 팩토리 인자 평가 순서에 기댄다 → 래퍼를 없애고 전표 생성 앞줄에서 `lockCurrentBusinessDate()`를 부른다. 설명은 `BusinessCalendar` 한 곳으로
    - 서비스 회계일 테스트는 DB 기본값 때문에 이 묶음을 가려내지 못한다 → 위에 명시
    - 취소의 회계일을 서비스 단위로 보는 테스트가 없다 → `AccountCancelTest`에 추가(변이로 확인)
  - ALTERNATIVE: 엔티티의 회계일 null 검사는 서비스 경로에선 들어올 수 없지만 `postedAt` 검사와 같은 패턴이고 ③-b 뒤 앞단 방어선이라 유지
  - DEFER
    - 취소 기간(`requireSameBankDay`)이 달력 날짜 기준이다. 토요일 입금(회계일 월요일)을 일요일에 취소하면 거부된다. "당일 취소"를 회계일 기준으로 바꿀지는 업무 규칙 결정 → 11c에서 묻는다
    - 전환 작업(④): 전환 트랜잭션은 business_day UPDATE 하나로 짧게(거래는 계좌 → business_day 순서로 잠가, 전환이 계좌를 잡으면 데드락), 공유 잠금이 이어질 때 전환이 `lock_timeout`에 걸리는지 테스트와 재시도
  - KEEP: 네 경로 모두 마지막에 읽고 빠진 경로 없음, 멱등 재요청은 잠그지 않음, `updatable = false`, 기계적 인자 수정, 테스트 격리(롤백되는 UPDATE·같은 값 UPDATE)

## 바뀐 파일

- `src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java`
- `src/main/java/com/pocketbank/account/domain/AccountService.java`
- `src/main/java/com/pocketbank/account/domain/BusinessCalendar.java` (주석 한 줄)
- 테스트: `BusinessCalendarTest`, `AccountServiceTest`, `AccountCancelTest`, `JournalEntryEntityTest`, `JournalEntryRepositoryTest`, `JournalCommitTest`, `TransactionHistoryQueryTest`
- `docs/changes/11b-business-day-3.md`, `ROADMAP.md`

메서드 인자가 바뀌어 테스트 파일이 7개다(5개는 인자 추가). 지침(2~3개)을 넘는다.

## 남은 작업

- ③-b V18: 회계일 DB 기본값과 `current_business_date()` 삭제, SQL로 전표를 넣는 테스트 8개가 회계일을 직접 쓰게
- ④ 영업일 전환 작업과 휴일 누락 경고

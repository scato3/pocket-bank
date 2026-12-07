# 레슨 11c · ②-d-1 중복 방어 정리: 원장 엔티티

- 범위: `JournalEntryEntity` 안에서 앞단이 이미 막는 검사를 지운다(서브 에이전트 감사의 R1, R3~R7). 나머지 Java 가드와 판단이 필요한 항목(A1~A7), 복잡한 CHECK 검토는 다음 묶음
- 상태: 푸시
- 사용자 결정: "앞에서 이미 막고 있는데 같은 로직으로 뒤에서 또 막는 방어 코드는 지운다". `requireBalanced()`의 차대 비교·빈 줄 검사는 남긴다. 새 가드나 추상화는 더하지 않는다

---

## 지운 것과 이미 막는 곳

| 지운 검사 | 이미 막는 곳 |
|---|---|
| 이체 전표: 보내는 계좌 id = 받는 계좌 id면 거부 | `AccountService`가 같은 계좌번호면 `SAME_ACCOUNT_TRANSFER`로 먼저 거부. 운영에서 이체 전표를 만드는 곳은 여기 하나 |
| `create()`: 종류·시각·회계일 null 거부 | 종류는 팩토리 상수, 시각은 `Instant.now(clock)`, 회계일은 `lockCurrentBusinessDate()`. 회계일은 NOT NULL 제약도 있다 |
| `requireBalanced()`: 목록·줄 null 거부 | 팩토리는 `List.of`(null을 넣을 수 없다), `reverse()`는 저장된 줄을 복사 |
| `Line` 생성자: 계정과목·차대 null, 고객예금 줄만 계좌, 금액 양수·원 단위 | 계정과목·차대·계좌 위치는 팩토리 상수. 금액은 `AccountEntity.requireWholeWon()`이 null·0 이하·소수를 거부한 값. DB CHECK(`ck_journal_lines_*`)도 남아 있다 |
| `reverse()` 안의 `requireReversible()` | `AccountService.cancel`이 원전표를 `FOR UPDATE`로 잠근 채 먼저 부른다. 운영에서 `reverse()`를 부르는 곳은 여기 하나 |
| `requireReversible()`: id null이면 거부 | 원전표는 언제나 DB에서 읽어 온다 |

## 운영 코드 diff

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java b/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
index ab6051a..74b3c16 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
@@ -90,10 +90,6 @@ class JournalEntryEntity {
     // 은행 안에서 돈이 옮겨 갈 뿐이라 현금 줄이 없다. 보내는 고객예금(부채)이 줄어 차변, 받는 고객예금이 늘어 대변
     static JournalEntryEntity transfer(
             long fromAccountId, long toAccountId, BigDecimal amount, Instant postedAt, LocalDate accountingDate) {
-        // 같은 계좌면 차대는 맞지만 아무 일도 없는 전표가 남는다
-        if (fromAccountId == toAccountId) {
-            throw new IllegalArgumentException("transfer accounts must differ");
-        }
         return create(
                 EntryType.TRANSFER,
                 postedAt,
@@ -105,15 +101,6 @@ class JournalEntryEntity {
 
     private static JournalEntryEntity create(
             EntryType entryType, Instant postedAt, LocalDate accountingDate, List<Line> lines) {
-        if (entryType == null) {
-            throw new IllegalArgumentException("entryType must not be null");
-        }
-        if (postedAt == null) {
-            throw new IllegalArgumentException("postedAt must not be null");
-        }
-        if (accountingDate == null) {
-            throw new IllegalArgumentException("accountingDate must not be null");
-        }
         requireBalanced(lines);
         JournalEntryEntity entry = new JournalEntryEntity();
         entry.entryType = entryType;
@@ -130,15 +117,12 @@ class JournalEntryEntity {
 
     // DB 는 차대를 검사하지 않는다. 모든 전표가 create() 를 거쳐 여기를 지난다
     private static void requireBalanced(List<Line> lines) {
-        if (lines == null || lines.isEmpty()) {
+        if (lines.isEmpty()) {
             throw new IllegalArgumentException("journal entry must have lines");
         }
         BigDecimal debit = BigDecimal.ZERO;
         BigDecimal credit = BigDecimal.ZERO;
         for (Line line : lines) {
-            if (line == null) {
-                throw new IllegalArgumentException("journal line must not be null");
-            }
             if (line.side() == Side.DEBIT) {
                 debit = debit.add(line.amount());
             } else {
@@ -151,10 +135,9 @@ class JournalEntryEntity {
     }
 
     // 이 전표를 취소됨으로 바꾸고 차대를 뒤집은 역분개 전표(전액)를 돌려준다
-    // 동시 취소는 호출하는 쪽이 원전표를 잠그고 부른다. 놓쳐도 reversal_of UNIQUE 가 두 번째 역분개를 막는다
+    // 호출하는 쪽이 원전표를 잠그고 requireReversible() 을 먼저 부른다. 놓치면 커밋 때 DB 제약(reversal_of UNIQUE, 역분개 재취소 CHECK)에 걸린다
     // 역분개는 취소한 날의 영업일 장부에 들어간다(원거래의 회계일이 아니다)
     JournalEntryEntity reverse(Instant postedAt, LocalDate accountingDate) {
-        requireReversible();
         List<Line> reversed = lines.stream()
                 .map(line -> new Line(
                         line.getLedgerAccount(),
@@ -170,9 +153,6 @@ class JournalEntryEntity {
 
     // 잔액을 바꾸기 전에 먼저 부른다. reverse() 는 상태를 바꾸므로 다른 검사가 모두 끝난 뒤에 부른다
     void requireReversible() {
-        if (id == null) {
-            throw new IllegalStateException("entry must be saved before reversal");
-        }
         if (entryType == EntryType.REVERSAL) {
             throw new BusinessException(ErrorCode.TRANSACTION_NOT_CANCELABLE);
         }
@@ -227,23 +207,6 @@ class JournalEntryEntity {
         REVERSED
     }
 
-    // 저장 전의 분개 줄 한 칸. DB 의 줄 단위 CHECK 와 같은 규칙을 만들 때 미리 본다
-    record Line(LedgerAccount ledgerAccount, Long accountId, Side side, BigDecimal amount) {
-
-        Line {
-            if (ledgerAccount == null || side == null) {
-                throw new IllegalArgumentException("ledgerAccount and side must not be null");
-            }
-            if ((ledgerAccount == LedgerAccount.CUSTOMER_DEPOSIT) != (accountId != null)) {
-                throw new IllegalArgumentException("only customer deposit lines must have an account");
-            }
-            if (amount == null || amount.signum() <= 0) {
-                throw new IllegalArgumentException("line amount must be positive");
-            }
-            // 소수는 DB 가 반올림해 저장해 차대가 맞아도 다른 금액이 남는다
-            if (amount.stripTrailingZeros().scale() > 0) {
-                throw new IllegalArgumentException("line amount must be a whole number of won");
-            }
-        }
-    }
+    // 저장 전의 분개 줄 한 칸
+    record Line(LedgerAccount ledgerAccount, Long accountId, Side side, BigDecimal amount) {}
 }
```

- `reverse()` 주석: 호출하는 쪽이 `requireReversible()`을 먼저 불러야 한다는 순서와, 놓치면 커밋 때 DB 제약(`uq_journal_entries_reversal_of`, `ck_journal_entries_reversal_not_reversed`)에 걸린다는 함정을 적었다

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `JournalEntryEntityTest` | 지운 검사만 보던 테스트 지움: 같은 계좌 이체 전표, 금액·시각·회계일 null, `Line` 금액·계좌·null 검사 3개, 저장하지 않은 전표 역분개. 재취소·역분개 취소 거부 테스트는 `reverse()` 대신 `requireReversible()`을 직접 부르게 바꾸고, 이제 확인할 게 없는 "상태도 그대로다" 단언을 뺌 |

서비스 수준 테스트는 그대로 남는다: `AccountServiceTest.같은_계좌로는_이체할_수_없다`, `AccountCancelTest`의 재취소·역분개 취소 거부.

## 확인

| 확인 | 결과 |
|---|---|
| 변이: `AccountService.cancel`의 `original.requireReversible()` 호출을 지움 | `AccountCancelTest` 2개 실패(원래대로 되돌림). 이제 이 호출이 유일한 가드이고 테스트가 지킨다 |

## 검증

- `./gradlew check` 종료 코드 0, 테스트 480개 통과
  - 첫 실행은 1시간 51분 걸리고 동시성 테스트 2개가 `Transaction timeout expired`로 실패했다. 실행 중 컴퓨터가 잠들어 벽시계 기준 트랜잭션 시간 상한을 넘긴 것으로 본다. 다시 돌려 51초에 통과했다
- 서브 에이전트 리뷰(읽기 전용)
  - MUST FIX: 없음. 운영에서 `JournalEntryEntity`를 부르는 곳은 `AccountService` 하나이고, 지운 검사마다 앞단 가드가 모든 경로에 있다
  - SHOULD IMPROVE(모두 반영): `reverse()` 주석이 두 번 취소만 말하고 역분개 재취소 CHECK는 빠졌다. "상태도 그대로다" 단언은 상태를 바꾸지 않는 `requireReversible()`을 부르게 된 뒤로 확인하는 게 없다
  - ALTERNATIVE: `reverse()`가 스스로 `requireReversible()`을 다시 부르는 이전 방식. 호출하는 곳이 하나이고 DB CHECK가 남아 지운 쪽이 사용자 원칙에 맞다
  - DEFER: `reverse()`를 부르는 곳이 늘어나면(배치 정정 등) 내부 검사를 되살릴지 다시 본다
  - KEEP: `requireBalanced()`(차대를 지키는 유일한 곳), `requireReversible()`의 두 분기(서비스가 실제로 부르는 업무 규칙), `Line` record(값 묶음)

## 바뀐 파일

- `src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java`
- `src/test/java/com/pocketbank/account/domain/JournalEntryEntityTest.java`
- `docs/changes/11c-closing-2d-1.md`, `ROADMAP.md`

## 남은 작업

- ②-d-2 나머지 Java 중복 방어(R8~R16): 개설 null 검사, 예금주 null, 쪽 크기 범위, 커서 null, `TransactionResult` null 검사, 결과 없는 멱등 기록, 계좌번호 범위, 거래 내역 `case null`, `TransactionPage` 방어 복사
- 판단이 필요한 것(A1~A7): 금액 null·양수를 DTO와 엔티티 중 어디에 둘지, `IdempotencyKey` 검사, `getLines()` 복사, 예외 처리기의 반환값 검증·traceId 대체 분기, `BusinessException` 4xx 검사
- 업무 규칙과 겹치는 복잡한 CHECK 개별 검토
- ③ 마감 로직

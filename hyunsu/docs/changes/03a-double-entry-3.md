# 레슨 3a · ③ Java 차대 검증

- 범위: 전표를 만드는 공통 메서드 `JournalEntryEntity.of`와 줄 값 `Line`에 검증을 넣었다. JPA 트랜잭션에서 DB 차대 위반이 나오는 모습도 확인했다
- 검증: `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 102개 통과

---

## 1. `src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java`

```diff
@@ -45,20 +45,56 @@ class JournalEntryEntity {
 
     // 고객이 맡긴 돈은 은행이 돌려줘야 할 부채라 대변 고객예금, 들어온 현금은 자산이라 차변
     static JournalEntryEntity deposit(long accountId, BigDecimal amount, Instant postedAt) {
-        if (amount == null) {
-            throw new IllegalArgumentException("amount must not be null");
+        return of(
+                EntryType.DEPOSIT,
+                postedAt,
+                List.of(
+                        new Line(LedgerAccount.CASH, null, Side.DEBIT, amount),
+                        new Line(LedgerAccount.CUSTOMER_DEPOSIT, accountId, Side.CREDIT, amount)));
+    }
+
+    // 전표 종류마다 이름 있는 팩토리(deposit 등)가 이 메서드로 줄을 조합한다
+    static JournalEntryEntity of(EntryType entryType, Instant postedAt, List<Line> lines) {
+        if (entryType == null) {
+            throw new IllegalArgumentException("entryType must not be null");
         }
         if (postedAt == null) {
             throw new IllegalArgumentException("postedAt must not be null");
         }
+        requireBalanced(lines);
         JournalEntryEntity entry = new JournalEntryEntity();
-        entry.entryType = EntryType.DEPOSIT;
+        entry.entryType = entryType;
         entry.postedAt = postedAt.truncatedTo(ChronoUnit.MICROS); // 이유는 AccountEntity.open 과 같다
-        entry.lines.add(new JournalLineEntity(entry, LedgerAccount.CASH, null, Side.DEBIT, amount));
-        entry.lines.add(new JournalLineEntity(entry, LedgerAccount.CUSTOMER_DEPOSIT, accountId, Side.CREDIT, amount));
+        for (Line line : lines) {
+            entry.lines.add(
+                    new JournalLineEntity(entry, line.ledgerAccount(), line.accountId(), line.side(), line.amount()));
+        }
         return entry;
     }
 
+    // V4 트리거도 커밋 때 같은 규칙을 본다. 여기서 먼저 막아 잘못된 전표가 DB 까지 가지 않게 한다
+    // 줄마다 금액이 양수이므로(Line 이 검사) 차변 합계 = 대변 합계면 차변·대변 줄이 각각 하나 이상 있다
+    private static void requireBalanced(List<Line> lines) {
+        if (lines == null || lines.isEmpty()) {
+            throw new IllegalArgumentException("journal entry must have lines");
+        }
+        BigDecimal debit = BigDecimal.ZERO;
+        BigDecimal credit = BigDecimal.ZERO;
+        for (Line line : lines) {
+            if (line == null) {
+                throw new IllegalArgumentException("journal line must not be null");
+            }
+            if (line.side() == Side.DEBIT) {
+                debit = debit.add(line.amount());
+            } else {
+                credit = credit.add(line.amount());
+            }
+        }
+        if (debit.compareTo(credit) != 0) {
+            throw new IllegalArgumentException("journal entry is not balanced");
+        }
+    }
+
     Long getId() {
         return id;
     }
@@ -79,4 +115,24 @@ class JournalEntryEntity {
     enum EntryType {
         DEPOSIT
     }
+
+    // 저장 전의 분개 줄 한 칸. V3 의 줄 단위 CHECK 와 같은 규칙을 만들 때 확인해 flush 때 DB 예외가 되기 전에 막는다
+    record Line(LedgerAccount ledgerAccount, Long accountId, Side side, BigDecimal amount) {
+
+        Line {
+            if (ledgerAccount == null || side == null) {
+                throw new IllegalArgumentException("ledgerAccount and side must not be null");
+            }
+            if ((ledgerAccount == LedgerAccount.CUSTOMER_DEPOSIT) != (accountId != null)) {
+                throw new IllegalArgumentException("only customer deposit lines must have an account");
+            }
+            if (amount == null || amount.signum() <= 0) {
+                throw new IllegalArgumentException("line amount must be positive");
+            }
+            // 소수는 DB 가 반올림해 저장한다(AccountEntity.requireWholeWon 참고). 차대가 맞아도 다른 금액이 남는다
+            if (amount.stripTrailingZeros().scale() > 0) {
+                throw new IllegalArgumentException("line amount must be a whole number of won");
+            }
+        }
+    }
 }
```

- `deposit`은 이제 `of`로 줄을 조합한다. 출금·이체 전표도 이름 있는 팩토리를 만들고 같은 `of`를 쓴다
- `Line`은 저장 전의 줄 한 칸이다. 생성자에서 V3의 줄 단위 CHECK와 같은 규칙(계정·방향 필수, 고객예금 줄에만 계좌, 금액 양수)과 원 단위 규칙을 확인한다
- `of`는 전표 종류·시각 필수, 줄 목록이 비거나 null 칸이 있으면 거부, 차변 합계와 대변 합계를 `compareTo`로 비교한다
- 원 단위가 아닌 금액의 위험은 `AccountEntity.requireWholeWon` 주석에 있다. 같은 설명을 반복하지 않고 그쪽을 가리킨다
- 예외는 지금까지처럼 `IllegalArgumentException`이다. 레슨 4에서 업무 오류로 바꾼다

## 2. `ROADMAP.md`, `docs/changes/03a-double-entry.md`

- ROADMAP: ③ ✅
- 레슨 정리 문서: 한눈에 보기, 2-3, 재현 → 수정, Q7·Q8

---

## 테스트 변경 (코드는 생략)

| 파일 | 바꾼 것 | 왜 |
|---|---|---|
| `JournalEntryEntityTest.java` | 차변 1000 / 대변 900 거부 | 차대 불일치 |
| `JournalEntryEntityTest.java` | 줄 없음, 차변 한 줄만 거부 | 빈 전표, 짝 없는 줄 |
| `JournalEntryEntityTest.java` | 1000 + (−1000) + 0으로 합계를 맞춰도 거부 | 음수·0 줄로 차대를 맞추는 경우 |
| `JournalEntryEntityTest.java` | 1000과 1000.0은 차대가 맞다 | `equals` 실수를 잡는다 |
| `JournalEntryEntityTest.java` | 100.5 양쪽 거부 | DB 반올림으로 트리거도 못 잡는 경우 |
| `JournalEntryEntityTest.java` | 고객예금 줄 계좌 없음, 현금 줄 계좌 있음 거부 | V3 CHECK와 같은 규칙 |
| `JournalEntryEntityTest.java` | 계정·방향·금액 null, 전표 종류 null, 목록의 null 칸 거부 | flush 때 DB 예외나 NPE가 되기 전에 |
| `JournalEntryEntityTest.java` | 만든 뒤 넘긴 목록을 바꿔도 전표 줄은 그대로 | 저장 전 전표가 몰래 바뀌지 않는다 |
| `JournalEntryRepositoryTest.java` | JPA 트랜잭션에서 저장 뒤 SQL로 금액을 어긋나게 하면 커밋 때 `DataIntegrityViolationException`(SQLState 23514), 계좌까지 전부 롤백 | 운영 경로의 예외 종류 확인(①의 남은 일). 실패 시를 위해 `finally`에서 정리 |

## 재현 → 통과

- 검증 없는 `of`를 먼저 만들고 `deposit`이 쓰게 바꿈: 어긋난·빈·한쪽만·0 이하가 섞인 줄로 전표가 만들어져 4개 실패 → `requireBalanced` 추가 후 통과
- 뮤테이션: `compareTo` → `equals`. 처음 테스트 값 `1.0E+3`으로는 통과했다(`0 + 1.0E+3`이 scale 0인 1000이 된다). 값을 `1000.0`으로 바꾸자 실패. 되돌림
- 검증 지적 재현: 100.5 양쪽, 고객예금 줄 계좌 없음, null 계정·방향·금액, null 전표 종류·목록 칸 → 4개 실패 → `Line` 생성자와 `of` 검사 추가 후 통과
- JPA 경로: 예외 종류를 출력해 `DataIntegrityViolationException | Hibernate transaction: Unable to commit against JDBC Connection; ERROR: ck_journal_entry_balanced ...` 확인 후 단언으로 고정
- 정리 확인: 두 줄을 모두 900으로 바꿔 커밋이 성공하게 하자 테스트가 `Expecting code to raise a throwable`로 실패하고 `finally`가 데이터를 지웠다. 되돌림

## 서브 에이전트 검증

`compareTo`·`signum` 사용, "양수이고 합계가 같으면 양쪽 줄이 있다"는 추론, 테스트의 scale 설명이 정확하다고 확인됐다. must-fix는 없었다.

| # | 지적 | 반영 |
|---|---|---|
| 1 | should-fix: 전표가 원 단위를 검사하지 않아 100.5 양쪽이 통과하고 DB가 101로 반올림 | `Line`에서 거부. 테스트 추가 |
| 2 | should-fix: null 전표 종류·계정, 계좌 없는 고객예금 줄이 flush 때 DB 예외 | `of`와 `Line`에서 거부. 테스트 추가 |
| 3 | should-fix: 커밋 경로 테스트가 회귀하면 데이터가 남는다 | `finally`에서 `CommittedAccounts.delete`, 계좌 0건 단언 추가 |
| 4 | nit: 목록 null 칸이 NPE | IAE로 거부 |
| 5 | nit: 메시지 대신 SQLState로 단언 | 23514 단언으로 바꿈 |
| 6 | nit: 테스트 주석이 V3 주석과 겹치고, "레슨 4에서 5xx"는 확인 안 된 계획 | 둘 다 지움 |
| 7 | nit: `Line` 이름이 `JournalLineEntity`와 헷갈릴 수 있다 | 변경 없음. `JournalEntryEntity.Line`으로 쓰이고 주석에 "저장 전의 줄"이라고 적었다 |

## 바뀐 파일

```
 M ROADMAP.md
 M docs/changes/03a-double-entry.md
 M src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
 M src/test/java/com/pocketbank/account/domain/JournalEntryEntityTest.java
 M src/test/java/com/pocketbank/account/domain/JournalEntryRepositoryTest.java
?? docs/changes/03a-double-entry-3.md
```

## 남은 작업

- ④ 고객예금 계정 잔액(대변 − 차변) = 계좌 잔액 합계 대사

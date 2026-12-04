# 레슨 11c · ②-b 트리거를 지우기 전에 Java 보장 확인

- 범위: 다음 묶음(V22)에서 원장 트리거(V4 차대, V10 추가 전용, V20 회계일)를 지운다. 그 전에 같은 규칙을 Java가 지키는지, 트리거 테스트를 지운 뒤에도 Java 테스트가 남는지 확인하고 빈 곳을 채운다
- 상태: 푸시
- 사용자 결정
  - "앞에서 이미 막고 있는데 같은 로직으로 뒤에서 또 막는 방어 코드는 지운다". 서브 에이전트 두 개로 DB·Java의 중복 방어를 찾았다
  - 순서: V21 먼저 커밋(`7165c29`) → Java 보장 확인과 필요한 테스트 정리(이 묶음) → V22로 기존 트리거·함수 제거
  - CHECK는 일괄로 지우지 않는다. 기본 데이터 범위 제약은 남기고, 업무 규칙과 겹치는 복잡한 CHECK만 하나씩 검토한다
  - `requireBalanced()`는 남긴다. `of()`는 밖에서 부를 필요가 없으면 private로
  - Java가 이미 충분히 보장하는 규칙에 새 가드나 추상화를 더하지 않는다

---

## 트리거 규칙별 Java 보장과 남는 테스트

| 트리거 규칙 | Java 보장 | V22 뒤에도 남는 테스트 |
|---|---|---|
| V4 차변 = 대변, 줄 있음 | 입금·출금·이체 팩토리가 같은 금액으로 차변·대변 두 줄을 만들고, `reverse()`는 차대만 뒤집는다. `requireBalanced()`가 마지막으로 본다 | `JournalEntryEntityTest` 세 종류·역분개 줄 구성, `JournalEntryRepositoryTest` 저장 뒤 다시 읽기 |
| V10 원장 지우기 금지 | `JournalEntryRepository`가 `Repository`만 상속해 delete가 없다. cascade는 PERSIST만. 앱 계정은 DELETE·TRUNCATE 권한이 없다 | `JournalEntryRepositoryTest.원장_저장소는_저장과_조회만_연다`, `AppDbRolePrivilegeTest` |
| V10 status 말고는 UPDATE 금지 | status 말고 모든 컬럼이 `updatable=false`, setter 없음, 앱 계정은 `UPDATE(status)`만 | `AppDbRolePrivilegeTest`, 앱 계정으로 도는 취소 테스트 |
| V10 POSTED → REVERSED만 | status는 `create`와 `reverse`에서만 바뀌고, `requireReversible()`이 먼저 막는다 | `JournalEntryEntityTest` 재취소·역분개 취소 거부, `AccountCancelTest` |
| V10·V20 기존 전표에 줄 추가 금지 | `lines`는 private이고 `create`에서만 채운다. `getLines()`는 복사본 | `JournalEntryEntityTest.밖에서_줄_목록을_바꿀_수_없다` |
| V20 회계일 = 현재 영업일 | `AccountService`가 입금·출금·이체·취소 네 경로에서 전표 직전에 `lockCurrentBusinessDate()`(`FOR SHARE`) | `AccountServiceTest.거래_전표의_회계일은_현재_영업일이다`(**입금만 보던 것을 출금·이체까지**), `AccountCancelTest` 역분개 회계일 |
| V20 전환과 직렬화 | `BusinessCalendar.lockCurrentBusinessDate()`의 `FOR SHARE` | `BusinessCalendarTest.입금_거래가_커밋되기_전에는_영업일_전환이_기다린다` |

빈 곳은 하나였다. 회계일을 확인하는 서비스 테스트가 입금만 봤다. 지금까지는 출금·이체에서 날짜가 틀려도 V20 트리거가 거부해 드러났지만, 트리거를 지우면 아무도 잡지 못한다.

## 운영 코드 diff

`of()`를 운영 코드에서 부르는 곳은 팩토리 세 개뿐이었다(밖에서는 테스트만 불렀다). private로 바꾸면 이미 private인 `create()`와 같고, 남는 차이는 "역분개는 `of()`로 만들 수 없다" 검사 하나다. 그런데 이 검사는 상수 타입만 넘기는 팩토리에서는 걸릴 수 없다. 그래서 `of()`를 지우고 팩토리가 `create()`를 바로 부르게 했다. 역분개는 `reverse()`로만 만들어진다.

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java b/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
index 4323c32..0cba571 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
@@ -66,7 +66,7 @@ class JournalEntryEntity {
 
     // 고객이 맡긴 돈은 은행이 돌려줘야 할 부채라 대변 고객예금, 들어온 현금은 자산이라 차변
     static JournalEntryEntity deposit(long accountId, BigDecimal amount, Instant postedAt, LocalDate accountingDate) {
-        return of(
+        return create(
                 EntryType.DEPOSIT,
                 postedAt,
                 accountingDate,
@@ -78,7 +78,7 @@ class JournalEntryEntity {
     // 입금의 반대 방향: 은행이 돌려줄 부채(고객예금)가 줄어 차변, 나간 현금은 자산 감소라 대변
     static JournalEntryEntity withdrawal(
             long accountId, BigDecimal amount, Instant postedAt, LocalDate accountingDate) {
-        return of(
+        return create(
                 EntryType.WITHDRAWAL,
                 postedAt,
                 accountingDate,
@@ -94,7 +94,7 @@ class JournalEntryEntity {
         if (fromAccountId == toAccountId) {
             throw new IllegalArgumentException("transfer accounts must differ");
         }
-        return of(
+        return create(
                 EntryType.TRANSFER,
                 postedAt,
                 accountingDate,
@@ -103,14 +103,6 @@ class JournalEntryEntity {
                         new Line(LedgerAccount.CUSTOMER_DEPOSIT, toAccountId, Side.CREDIT, amount)));
     }
 
-    // 역분개는 reverse() 로만 만든다. 여기서 만들면 원전표 번호가 없어 ck_journal_entries_reversal_of 에 걸린다
-    static JournalEntryEntity of(EntryType entryType, Instant postedAt, LocalDate accountingDate, List<Line> lines) {
-        if (entryType == EntryType.REVERSAL) {
-            throw new IllegalArgumentException("reversal entries are created by reverse()");
-        }
-        return create(entryType, postedAt, accountingDate, lines);
-    }
-
     private static JournalEntryEntity create(
             EntryType entryType, Instant postedAt, LocalDate accountingDate, List<Line> lines) {
         if (entryType == null) {
```

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `AccountServiceTest` | `거래_전표의_회계일은_현재_영업일이다`: 입금만 보던 것을 입금·출금·이체 세 거래로 |
| `JournalEntryEntityTest` | `of()`로 직접 만들던 테스트를 지움(차대 불일치, 줄 없음·한쪽만, 종류 null·빈 칸, 표현이 다른 같은 금액, 넘긴 목록 바꾸기, 역분개를 `of()`로). 금액 0 이하·원 단위가 아닌 금액은 `Line`을 직접 만들어 보는 테스트로 옮김. 잘못 붙어 있던 주석 한 줄 정리 |

## 재현 → 수정

| 확인 | 결과 |
|---|---|
| 변이: 출금 경로의 회계일을 `lockCurrentBusinessDate().plusDays(1)`로 | `거래_전표의_회계일은_현재_영업일이다` 실패(원래대로 되돌림). 지금은 V20 트리거 때문에 다른 출금 테스트 4개도 함께 실패하지만, V22 뒤에는 이 테스트만 잡는다 |

## 검증

- `./gradlew check` 종료 코드 0, 테스트 508개 통과(그 뒤 테스트 주석 한 줄만 고침)
- 서브 에이전트 리뷰(읽기 전용)
  - MUST FIX: 없음
  - SHOULD IMPROVE
    - `requireBalanced()`의 거부 경로와 `entryType == null`·`line == null` 검사는 이제 어떤 호출로도 닿지 않고 테스트도 없다. `requireBalanced()`는 사용자 결정으로 남긴다(구조로 보장하고, 이 검사는 테스트로 확인하지 않는 마지막 방어). null 검사들은 중복 방어 묶음에서 같이 다룬다
    - 원장 `TRUNCATE journal_entries`를 권한으로 막는다는 확인이 트리거 테스트에만 있다 → V22 묶음에서 `AppDbRolePrivilegeTest` 목록에 더한다
  - ALTERNATIVE: `requireBalanced()`를 열어 직접 테스트. 테스트만을 위해 범위를 넓히는 것이라 하지 않음
  - DEFER: 앱 계정이 SQL로 직접 하는 경우(지난 전표에 줄 한 쌍 더하기, `UPDATE status`로 되돌리기, 틀린 회계일 INSERT)는 V22 뒤 DB가 막지 않는다. Java 경로에는 그런 길이 없다
  - KEEP: `of()` 제거, 금액 검사를 `Line` 테스트로 옮김, "표현이 달라도"·"넘긴 목록" 테스트 삭제(팩토리가 같은 금액 객체를 쓰고 `create`가 목록을 옮겨 담는다)

## 바뀐 파일

- `src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java`
- `src/test/java/com/pocketbank/account/domain/AccountServiceTest.java`
- `src/test/java/com/pocketbank/account/domain/JournalEntryEntityTest.java`
- `docs/changes/11c-closing-2b.md`, `ROADMAP.md`

## 남은 작업

- ②-c V22: 트리거 8개·함수 5개 DROP. 깨지는 트리거 테스트 정리(`JournalTableConstraintTest` V4·V10, `JournalCommitTest`, `BusinessCalendarTableTest` V20, `BusinessCalendarTest`의 SQL 전표 잠금 테스트). replica 우회 헬퍼(`TestAccounts`, `TrialBalanceTest`)와 `JournalEntryRepositoryTest`의 영업일 UPDATE가 필요 없는지. 트리거를 가리키는 주석(`JournalEntryEntity` 차대 검사·Status, 테스트 여러 곳). `AppDbRolePrivilegeTest`에 `TRUNCATE journal_entries`
- 그다음: Java 중복 방어(서브 에이전트 감사의 R1~R16, 애매 A1~A7)를 사용자와 하나씩 정리, 업무 규칙과 겹치는 복잡한 CHECK 개별 검토
- ③ 마감 로직

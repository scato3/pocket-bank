# 레슨 4 · ②-b 출금 전표 (차변 고객예금 / 대변 현금, V6 entry_type CHECK에 WITHDRAWAL)

- 범위: 출금 전표 팩토리 `JournalEntryEntity.withdrawal`과 `EntryType.WITHDRAWAL`, DB가 이 값을 받도록 V6 마이그레이션. 서비스에서 출금과 전표를 한 트랜잭션으로 묶는 일은 ③
- 상태: 커밋 전
- 코드 파일 5개: 운영 `JournalEntryEntity`·`V6`, 테스트 `JournalEntryEntityTest`·`JournalEntryRepositoryTest`·`LedgerReconciliationTest`. enum 값과 DB CHECK는 따로 넣으면 저장이 실패하므로 한 묶음에 둔다. 마지막 테스트 파일은 V6 때문에 틀린 말이 된 주석과 전표 종류 값만 고쳤다

---

## 운영 코드

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java b/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
@@ -53,6 +53,16 @@ class JournalEntryEntity {
                         new Line(LedgerAccount.CUSTOMER_DEPOSIT, accountId, Side.CREDIT, amount)));
     }
 
+    // 입금의 반대 방향: 은행이 돌려줄 부채(고객예금)가 줄어 차변, 나간 현금은 자산 감소라 대변
+    static JournalEntryEntity withdrawal(long accountId, BigDecimal amount, Instant postedAt) {
+        return of(
+                EntryType.WITHDRAWAL,
+                postedAt,
+                List.of(
+                        new Line(LedgerAccount.CUSTOMER_DEPOSIT, accountId, Side.DEBIT, amount),
+                        new Line(LedgerAccount.CASH, null, Side.CREDIT, amount)));
+    }
+
     // 전표 종류마다 이름 있는 팩토리(deposit 등)가 이 메서드로 줄을 조합한다
     static JournalEntryEntity of(EntryType entryType, Instant postedAt, List<Line> lines) {
         if (entryType == null) {
@@ -111,9 +121,10 @@ class JournalEntryEntity {
         return List.copyOf(lines);
     }
 
-    // 값을 추가하면 V3 의 ck_journal_entries_entry_type 도 새 마이그레이션으로 함께 바꾼다
+    // 값을 추가하면 ck_journal_entries_entry_type(마지막 정의는 V6)도 새 마이그레이션으로 함께 바꾼다. 안 바꾸면 저장할 때 DB 가 거부한다
     enum EntryType {
-        DEPOSIT
+        DEPOSIT,
+        WITHDRAWAL
     }
 
     // 저장 전의 분개 줄 한 칸. V3 의 줄 단위 CHECK 와 같은 규칙을 만들 때 확인해 flush 때 DB 예외가 되기 전에 막는다
diff --git a/src/main/resources/db/migration/V6__allow_withdrawal_entry_type.sql b/src/main/resources/db/migration/V6__allow_withdrawal_entry_type.sql
new file mode 100644
--- /dev/null
+++ b/src/main/resources/db/migration/V6__allow_withdrawal_entry_type.sql
@@ -0,0 +1,5 @@
+-- 출금 전표(레슨 4). 이미 적용된 V3 는 고치지 않는다(Flyway 체크섬이 바뀌어 기존 DB 에서 앱이 시작되지 않는다)
+ALTER TABLE journal_entries DROP CONSTRAINT ck_journal_entries_entry_type;
+
+ALTER TABLE journal_entries
+    ADD CONSTRAINT ck_journal_entries_entry_type CHECK (entry_type IN ('DEPOSIT', 'WITHDRAWAL'));
```

- `JournalEntryEntity.withdrawal`: 입금 전표의 반대 방향이다. 고객예금(부채)이 줄어 차변, 현금(자산)이 나가 대변이다. 금액은 양수로 적고 방향은 차변·대변으로만 나타낸다
- `EntryType.WITHDRAWAL`: enum 위 주석이 가리키는 마이그레이션을 V3에서 마지막 정의인 V6으로 바꾸고, 안 바꾸면 무엇이 깨지는지를 적었다
- V6: 적용된 V3은 고치지 않는다(Flyway 체크섬). 같은 이름의 CHECK를 지우고 `WITHDRAWAL`을 넣어 다시 만든다. 로컬 개발 DB는 실행 중이 아니어서 V6이 적용된 곳은 테스트 컨테이너뿐이다(커밋 전 주석 수정이 체크섬 문제를 만들지 않는다)

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `JournalEntryEntityTest` | 출금 전표가 `WITHDRAWAL`이고 줄이 [고객예금·차변·계좌 7·300], [현금·대변·계좌 없음·300] 순서인지 |
| `JournalEntryRepositoryTest` | 실제 DB에 출금 전표를 저장하고 다시 읽어 종류·두 줄이 그대로인지(DB CHECK·계정과목 외래 키를 거친다. 롤백 테스트라 커밋 때 도는 V4 차대 트리거는 ③ 서비스 테스트에서) / `EntryType`의 모든 값을 DB에 넣어 보는 테스트 추가: enum에 값을 넣고 마이그레이션을 빠뜨리면 잡힌다 |
| `LedgerReconciliationTest` | 고객예금 차변 줄 테스트가 "V3 CHECK가 DEPOSIT만 허용"이라며 `DEPOSIT`으로 넣던 것을 `WITHDRAWAL`로, 그 주석 삭제 |

## 검증

- 재현: enum과 팩토리만 넣고 V6 없이 돌리자 저장 테스트 1개 실패(`DataIntegrityViolationException`, `ck_journal_entries_entry_type`). 엔티티 테스트는 DB를 거치지 않아 처음부터 통과했다
- 수정 후: `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 125개 통과(실패·에러 0)
- enum ↔ DB CHECK 테스트: V6에서 `WITHDRAWAL`을 잠시 빼고 돌리자 `ck_journal_entries_entry_type` 위반으로 실패하는 것을 확인하고 V6을 되돌렸다

### 서브 에이전트 검증

| 구분 | 지적 | 처리 |
|---|---|---|
| must-fix | 없음. 분개 방향, V3 줄 CHECK·V4 차대 트리거·V5 계정과목 외래 키, 대사 부호(고객예금 차변은 뺌), V6(파일 하나가 한 트랜잭션이라 DROP 후 ADD 실패해도 CHECK 없는 상태가 남지 않음, 기존 행은 모두 `DEPOSIT`) 모두 맞다 | — |
| should | `LedgerReconciliationTest`의 "DEPOSIT만 허용(V3 CHECK)" 주석이 V6 뒤로는 틀리다 | `WITHDRAWAL`로 넣고 주석 삭제 |
| should | 새 저장 테스트 주석이 "V3 의 CHECK"를 가리킨다 | 주석 삭제(아래 enum ↔ DB 테스트가 같은 내용을 설명) |
| should | enum과 DB CHECK가 어긋나는 걸 직접 막는 테스트가 없다(`LedgerAccount`에는 있다) | `EntryType.values()`를 모두 넣어 보는 테스트 추가, 실패 재현 확인 |
| nit | 롤백 테스트라 V4 차대 트리거가 출금 저장 테스트에서 돌지 않는다 | ③ 서비스 테스트(커밋 경로)에서 확인 |
| nit | 운영 규모라면 `ADD CONSTRAINT … NOT VALID` → `VALIDATE CONSTRAINT`로 나눠 긴 잠금을 피한다 | 레슨 문서에 적음 |
| nit | `Line` 위 주석 "V3 의 줄 단위 CHECK"가 조금 낡았다(계정과목은 V5에서 외래 키로) | 이번 범위 밖이라 그대로 |

## 바뀐 파일

- `src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java`
- `src/main/resources/db/migration/V6__allow_withdrawal_entry_type.sql` (새 파일)
- `src/test/java/com/pocketbank/account/domain/JournalEntryEntityTest.java`
- `src/test/java/com/pocketbank/account/domain/JournalEntryRepositoryTest.java`
- `ROADMAP.md`, `docs/changes/04-withdrawal.md`, 이 문서

## 남은 작업

- ③ 출금 서비스·정문·API: `AccountService.withdraw`가 `account.withdraw` + `JournalEntryEntity.withdrawal` 저장을 한 트랜잭션으로, 422 `INSUFFICIENT_BALANCE`, 출금 뒤에도 원장 ↔ 잔액 대사가 맞는지
- 레슨 5: 동시 출금

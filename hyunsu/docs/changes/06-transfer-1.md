# 레슨 6 · ① 이체 전표 (차변 고객예금(보내는 계좌) / 대변 고객예금(받는 계좌), V7)

- 범위: 이체 전표 팩토리 `JournalEntryEntity.transfer`와 `EntryType.TRANSFER`, DB가 이 값을 받도록 V7 마이그레이션. 이체 서비스(락 순서·데드락)는 ②
- 상태: 커밋 전
- 계획: 레슨 6을 ① 이체 전표 → ② 이체 서비스(데드락 재현 → 락 순서) → ③ HTTP API로 나눴다(ROADMAP)
- 코드 파일 4개: 운영 `JournalEntryEntity`·`V7`, 테스트 `JournalEntryEntityTest`·`JournalEntryRepositoryTest`. enum 값과 DB CHECK는 따로 넣으면 저장이 실패해 한 묶음에 둔다(레슨 4 ②-b와 같은 구성)

---

## 운영 코드

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java b/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
@@ -63,6 +63,20 @@ class JournalEntryEntity {
                         new Line(LedgerAccount.CASH, null, Side.CREDIT, amount)));
     }
 
+    // 은행 안에서 돈이 옮겨 갈 뿐이라 현금 줄이 없다. 보내는 고객예금(부채)이 줄어 차변, 받는 고객예금이 늘어 대변
+    static JournalEntryEntity transfer(long fromAccountId, long toAccountId, BigDecimal amount, Instant postedAt) {
+        // 같은 계좌면 차대는 맞지만 아무 일도 없는 전표가 남는다. 서버 불변식이라 IllegalArgumentException 이다
+        if (fromAccountId == toAccountId) {
+            throw new IllegalArgumentException("transfer accounts must differ");
+        }
+        return of(
+                EntryType.TRANSFER,
+                postedAt,
+                List.of(
+                        new Line(LedgerAccount.CUSTOMER_DEPOSIT, fromAccountId, Side.DEBIT, amount),
+                        new Line(LedgerAccount.CUSTOMER_DEPOSIT, toAccountId, Side.CREDIT, amount)));
+    }
+
     // 전표 종류마다 이름 있는 팩토리(deposit 등)가 이 메서드로 줄을 조합한다
     static JournalEntryEntity of(EntryType entryType, Instant postedAt, List<Line> lines) {
         if (entryType == null) {
@@ -121,10 +135,11 @@ class JournalEntryEntity {
         return List.copyOf(lines);
     }
 
-    // 값을 추가하면 ck_journal_entries_entry_type(마지막 정의는 V6)도 새 마이그레이션으로 함께 바꾼다. 안 바꾸면 저장할 때 DB 가 거부한다
+    // 값을 추가하면 ck_journal_entries_entry_type(마지막 정의는 V7)도 새 마이그레이션으로 함께 바꾼다. 안 바꾸면 저장할 때 DB 가 거부한다
     enum EntryType {
         DEPOSIT,
-        WITHDRAWAL
+        WITHDRAWAL,
+        TRANSFER
     }
 
     // 저장 전의 분개 줄 한 칸. V3 의 줄 단위 CHECK 와 같은 규칙을 만들 때 확인해 flush 때 DB 예외가 되기 전에 막는다
diff --git a/src/main/resources/db/migration/V7__allow_transfer_entry_type.sql b/src/main/resources/db/migration/V7__allow_transfer_entry_type.sql
new file mode 100644
--- /dev/null
+++ b/src/main/resources/db/migration/V7__allow_transfer_entry_type.sql
@@ -0,0 +1,5 @@
+-- 이체 전표(레슨 6). 적용된 V6 는 고치지 않는다(이유는 V6 와 같다)
+ALTER TABLE journal_entries DROP CONSTRAINT ck_journal_entries_entry_type;
+
+ALTER TABLE journal_entries
+    ADD CONSTRAINT ck_journal_entries_entry_type CHECK (entry_type IN ('DEPOSIT', 'WITHDRAWAL', 'TRANSFER'));
```

- `JournalEntryEntity.transfer`: 현금 줄 없이 고객예금 두 줄. 보내는 쪽 차변, 받는 쪽 대변. 같은 계좌면 `IllegalArgumentException`(서버 불변식. 고객 요청은 ② 서비스가 업무 오류로 먼저 거부한다)
- `EntryType.TRANSFER`: enum 위 주석이 가리키는 마지막 정의를 V7로 바꿨다
- V7: 적용된 V6은 고치지 않고 같은 이름의 CHECK를 지운 뒤 `TRANSFER`를 넣어 다시 만든다

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `JournalEntryEntityTest` | 이체 전표가 `TRANSFER`이고 줄이 [고객예금·차변·계좌 7·300], [고객예금·대변·계좌 8·300] / 같은 계좌면 `IllegalArgumentException` |
| `JournalEntryRepositoryTest` | 두 번째 계좌를 만들어 이체 전표를 실제 DB에 저장하고 다시 읽어 종류, 그리고 줄마다 계정과목·차대·계좌·금액이 그대로인지(현금 줄 없음) |

## 검증

- 재현: 팩토리와 enum만 넣고 V7 없이 돌리자 2개 실패. 새 이체 저장 테스트, 그리고 레슨 4 ②-b에서 만든 "코드의 전표 종류는 모두 DB가 허용한다"가 `ck_journal_entries_entry_type`에 걸렸다
- 수정 후: `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 148개 통과(실패·에러 0). 서브 에이전트 반영 뒤 다시 실행해도 같다

### 서브 에이전트 검증

| 구분 | 지적 | 처리 |
|---|---|---|
| must-fix | 없음. 분개, V3 줄 CHECK·V4 차대 트리거·V5 외래 키, 대사 부호(계좌별로 모아 보내는 쪽 −, 받는 쪽 +), 같은 계좌 가드의 위치와 예외 종류, V7 모두 맞음 | — |
| should | 한 전표에 고객예금 두 줄인 이체로 대사를 확인한 테스트가 없다 | ② 서비스 테스트에서 실제 커밋 뒤 두 계좌 대사를 확인한다 |
| should | 이체 저장 테스트가 계정과목·금액을 보지 않는다 | 4개(계정과목·차대·계좌·금액) 모두 확인 |
| should | 주석 "고객 요청은 서비스가 먼저 업무 오류로 거부한다"가 아직 없는 코드(②)를 사실처럼 쓴다 | "서버 불변식이라 IllegalArgumentException 이다"로 |
| should | `CommittedAccounts`는 전표 단위로 지워서, 이체 테스트에서 한 계좌만 지우면 상대 계좌의 원장 줄이 빠진다 | ② 이체 테스트는 두 계좌를 모두 지운 뒤에만 정리가 끝난 것으로 본다(②에서 반영) |
| nit | 테스트 계좌번호 `T-0000000202`를 같은 클래스의 다른 테스트도 쓴다 | `T-0000000203`으로 |
| nit | V3 → V6 → V7로 CHECK를 세 번 다시 만들었다. `entry_types` 참조 테이블 + 외래 키로 바꾸면 반복이 사라진다 | 지금은 그대로, 레슨 문서 Q2로 |
| nit | V7의 두 ALTER를 한 문장으로 합칠 수 있다 | V6와 모양을 맞춰 그대로 |

## 바뀐 파일

- `src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java`
- `src/main/resources/db/migration/V7__allow_transfer_entry_type.sql` (새 파일)
- `src/test/java/com/pocketbank/account/domain/JournalEntryEntityTest.java`
- `src/test/java/com/pocketbank/account/domain/JournalEntryRepositoryTest.java`
- `ROADMAP.md`, `docs/changes/06-transfer.md`(새 레슨 문서), 이 문서

## 남은 작업

- ② 이체 서비스: A→B와 B→A를 동시에 보내 데드락 재현 → 두 계좌를 항상 같은 순서로 잠금, 같은 계좌 이체는 업무 오류, 이체 뒤 대사
- ③ 이체 HTTP API

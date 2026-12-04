# 레슨 11c · ②-c DB 트리거 지우기 (V22)

- 범위: 원장 트리거 8개와 함수 5개를 지운다(V4 차대, V10 추가 전용, V20 회계일). 그 트리거만 확인하던 테스트와 트리거를 우회하던 테스트 헬퍼를 정리한다
- 상태: 푸시
- 사용자 결정: 업무 규칙은 엔티티·서비스가 지키고, DB에는 선언형 제약(PK·UNIQUE·FK·NOT NULL·범위 CHECK)과 앱 계정 권한만 둔다. 앱 밖에서 SQL로 쓰는 경로가 없고, 소유자는 트리거를 끄거나 지울 수 있어 의도적 변경도 못 막는다. 정말 고쳐야 할 데이터가 생기면 트리거가 매번 막는다
- 같은 규칙을 Java가 지키는지, 그 Java 테스트가 남는지는 ②-b(`11c-closing-2b.md`)에서 확인했다

---

## 지운 뒤 무엇이 막나

| 규칙 | 지운 트리거 | 이제 막는 곳 |
|---|---|---|
| 차변 = 대변 | V4 `ck_journal_entry_balanced_*` | 팩토리·`reverse()`가 차대를 맞춰 만들고 `requireBalanced()`가 본다. 사후 탐지는 시산표 대사 작업 |
| 원장 수정·삭제 금지 | V10 `journal_*_append_only`, `*_no_truncate` | 앱 계정 권한(원장 DELETE·TRUNCATE 없음, 전표는 `UPDATE(status)`만), 저장소에 delete 없음, `updatable=false` |
| 취소 상태는 POSTED → REVERSED만 | V10 `reject_journal_change()` | `requireReversible()` |
| 회계일 = 현재 영업일 | V20 `ck_journal_*_accounting_date` | `AccountService` 네 경로의 `lockCurrentBusinessDate()`(`FOR SHARE`) |

## 운영 코드 diff

```diff
new file
--- /dev/null
+++ b/hyunsu/src/main/resources/db/migration/V22__drop_journal_triggers.sql
@@ -0,0 +1,17 @@
+-- 원장 규칙(차대, 추가 전용, 회계일 = 현재 영업일)은 엔티티·서비스가 지킨다. DB 에는 선언형 제약과 앱 계정 권한만 둔다
+-- 앱 계정은 원장 DELETE·TRUNCATE 권한이 없고 전표는 status 만 UPDATE 할 수 있다(V11)
+DROP TRIGGER ck_journal_entry_balanced_lines ON journal_lines;
+DROP TRIGGER ck_journal_entry_balanced_entries ON journal_entries;
+DROP FUNCTION check_journal_entry_balanced_trigger();
+DROP FUNCTION check_journal_entry_balanced(BIGINT);
+
+DROP TRIGGER journal_lines_append_only ON journal_lines;
+DROP TRIGGER journal_entries_append_only ON journal_entries;
+DROP TRIGGER journal_lines_no_truncate ON journal_lines;
+DROP TRIGGER journal_entries_no_truncate ON journal_entries;
+DROP FUNCTION reject_journal_change();
+
+DROP TRIGGER ck_journal_entry_accounting_date ON journal_entries;
+DROP TRIGGER ck_journal_line_accounting_date ON journal_lines;
+DROP FUNCTION check_journal_entry_accounting_date();
+DROP FUNCTION check_journal_line_accounting_date();
```

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java b/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
index 0cba571..ab6051a 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
@@ -128,7 +128,7 @@ class JournalEntryEntity {
         return entry;
     }
 
-    // DB 트리거도 커밋 때 같은 규칙(차변 합계 = 대변 합계)을 본다. 여기서 먼저 막는다
+    // DB 는 차대를 검사하지 않는다. 모든 전표가 create() 를 거쳐 여기를 지난다
     private static void requireBalanced(List<Line> lines) {
         if (lines == null || lines.isEmpty()) {
             throw new IllegalArgumentException("journal entry must have lines");
@@ -221,7 +221,7 @@ class JournalEntryEntity {
         REVERSAL
     }
 
-    // ck_journal_entries_status 와 같은 값. 원장에서 허용하는 UPDATE 는 POSTED → REVERSED 하나다(DB 트리거)
+    // ck_journal_entries_status 와 같은 값. 원장에서 허용하는 UPDATE 는 POSTED → REVERSED 하나다(reverse())
     enum Status {
         POSTED,
         REVERSED
```

- 트리거를 먼저, 함수를 나중에 지운다. `IF EXISTS`를 쓰지 않아 이름이나 시그니처가 틀리면 마이그레이션이 실패한다. 그래서 다 지워졌는지는 마이그레이션 성공으로 확인된다
- 적용된 V4·V10·V20은 고치지 않는다(Flyway 체크섬). 그 머리 주석의 트리거 설명은 V22 주석이 대신한다
- `JournalEntryEntity`: 트리거를 가리키던 주석 두 줄을 고쳤다. 차대 검사 주석은 "DB는 차대를 검사하지 않는다"는 함정으로 남겼다

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `JournalCommitTest` | 지움. 세 테스트 모두 V4·V10 트리거가 커밋 때 거부하는지 보던 것 |
| `JournalTableConstraintTest` | V4 차대 4개, V10 추가 전용 8개(파라미터 포함)와 그 헬퍼(`checkDeferredConstraintsNow`, `assertAppendOnly`) 지움. CHECK·FK·UNIQUE 테스트는 남김 |
| `BusinessCalendarTableTest` | V20 회계일 트리거 테스트 4개와 "추가 전용 트리거가 다시 켜졌는지" 테스트 지움. 회계일 NOT NULL 테스트는 남김 |
| `BusinessCalendarTest` | SQL로 넣은 전표가 트리거로 영업일을 잠그는지 보던 테스트 지움. 앱 경로의 `FOR SHARE` 테스트는 남김 |
| `AppDbRolePrivilegeTest` | `TRUNCATE journal_entries`를 권한 목록에 더함(이제 권한이 유일한 방어선). 테스트 이름에서 "트리거를 끌 수 없다"를 뺌. `SET session_replication_role = replica`는 FK 검사도 꺼서 남김 |
| `TestAccounts` | `session_replication_role = replica/origin` 전환을 지움. 멱등 기록 → 줄 → 전표 → 계좌 순서라 FK를 켠 채 지워진다. 순서가 틀리면 이제 FK 오류로 바로 드러난다 |
| `TrialBalanceTest` | 트리거 우회 헬퍼를 소유자 접속 헬퍼(`asOwner`)로. 테스트 이름에서 "트리거를 우회한"을 뺌 |
| `JournalEntryRepositoryTest` | 준비에서 영업일을 테스트 날짜로 바꾸던 UPDATE 지움(트리거 때문에 필요했다) |
| `TestcontainersConfiguration`, `ReconciliationJobTest`, `AccountServiceTest` | 트리거를 가리키던 주석 정리 |

## 재현 → 수정

| 확인 | 결과 |
|---|---|
| 원장 두 테이블에 업무 트리거가 없는지 보는 테스트(pg_trigger, 내부 트리거 제외) | V22 전 실패 → V22 뒤 통과. 리뷰를 반영해 확인한 뒤 지웠다(V22가 `IF EXISTS` 없이 지워 마이그레이션 성공이 같은 걸 증명하고, 남겨 두면 새 트리거를 막는 가상 방어다) |

## 검증

- `./gradlew check` 종료 코드 0, 테스트 486개 통과
- 서브 에이전트 리뷰(읽기 전용)
  - MUST FIX: 없음
  - SHOULD IMPROVE(모두 반영): 트리거가 없는지 보는 테스트 지움, `TrialBalanceTest.asOwner`를 한 줄로
  - ALTERNATIVE(반영): `JournalEntryEntity` 차대 주석을 함정만 남긴 문구로. 운영 중에 V22를 적용한다면 `lock_timeout`과 함께(학습 프로젝트라 참고만)
  - DEFER: 불균형 전표를 커밋하고 정리하지 않는 테스트가 생기면 이제 DB가 거부하지 않아 공유 컨테이너에 남는다. 시산표·대사 테스트가 DB 전체 균형에 기대므로, SQL로 원장을 커밋하는 테스트가 늘면 다시 본다(`TrialBalanceTest`의 정리 뒤 단언이 지금은 잡는다)
  - KEEP: V22에 빠진 트리거·함수 없음(이름·테이블·시그니처 원본과 같음), 지운 객체를 참조하는 곳 없음, V1~V21 수정 없음, `TestAccounts` 삭제 순서, 지운 테스트 중 남겨야 했던 것 없음

## 바뀐 파일

- `src/main/resources/db/migration/V22__drop_journal_triggers.sql` (새 파일)
- `src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java` (주석)
- 테스트 11개(위 표, `JournalCommitTest` 삭제 포함). 테스트만 고치는 정리라 한 묶음으로 묶었다
- `docs/changes/11c-closing-2c.md`, `ROADMAP.md`

## 남은 작업

- ②-d 중복 방어 정리: Java 가드(서브 에이전트 감사의 R1~R16, 애매 A1~A7)와 업무 규칙과 겹치는 복잡한 CHECK를 하나씩
- ③ 마감 로직

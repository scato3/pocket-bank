# 레슨 3a · ② 계정과목 테이블

- 범위: 계정과목을 V3의 문자열 CHECK에서 `ledger_accounts` 테이블 + 외래 키로 옮겼다. Java 차대 검증은 ③
- 검증: `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 92개 통과

---

## 1. `src/main/resources/db/migration/V5__create_ledger_accounts.sql` (새 파일)

```diff
+-- 계정과목표. 분개 줄의 계정과목을 V3 의 문자열 CHECK 대신 이 테이블의 외래 키로 막는다
+-- 계정을 추가할 때 CHECK 를 지우고 다시 만드는 대신 행 하나를 넣으면 되고, 계정마다 종류·정상 잔액 방향을 함께 둔다
+CREATE TABLE ledger_accounts (
+    code VARCHAR(30) PRIMARY KEY,
+    name VARCHAR(50) NOT NULL,
+    account_type VARCHAR(20) NOT NULL,
+    -- 잔액이 늘어나는 쪽. 계정 잔액은 정상 방향 합계 − 반대 방향 합계로 계산한다(고객예금이면 대변 − 차변)
+    -- 종류에서 계산하지 않고 따로 둔다. 대손충당금처럼 자산인데 대변이 정상인 차감 계정이 있다
+    normal_side VARCHAR(6) NOT NULL,
+    CONSTRAINT ck_ledger_accounts_account_type
+        CHECK (account_type IN ('ASSET', 'LIABILITY', 'EQUITY', 'REVENUE', 'EXPENSE')),
+    CONSTRAINT ck_ledger_accounts_normal_side CHECK (normal_side IN ('DEBIT', 'CREDIT'))
+);
+
+INSERT INTO ledger_accounts (code, name, account_type, normal_side) VALUES
+    ('CASH', '현금', 'ASSET', 'DEBIT'),
+    ('CUSTOMER_DEPOSIT', '고객예금', 'LIABILITY', 'CREDIT');
+
+ALTER TABLE journal_lines DROP CONSTRAINT ck_journal_lines_ledger_account;
+
+ALTER TABLE journal_lines
+    ADD CONSTRAINT fk_journal_lines_ledger_account FOREIGN KEY (ledger_account) REFERENCES ledger_accounts (code);
+
+-- 외래 키에는 인덱스가 자동으로 생기지 않는다. 계정별 합계(대사)와 계정과목 삭제 시 참조 확인에 쓴다
+CREATE INDEX ix_journal_lines_ledger_account ON journal_lines (ledger_account);
```

- 기존 행은 V3 CHECK 때문에 `CASH`·`CUSTOMER_DEPOSIT`뿐이고 시드가 외래 키보다 먼저 들어가서, 외래 키 추가가 실패하지 않는다
- Flyway는 PostgreSQL에서 파일 하나를 한 트랜잭션으로 실행한다. CHECK를 지우고 외래 키를 거는 사이에 제약이 빈 순간이 밖에서 보이지 않는다
- `ddl-auto: validate`는 엔티티에 연결된 테이블만 본다. 엔티티가 없는 새 테이블이라 영향이 없다

## 2. `src/main/java/com/pocketbank/account/domain/JournalLineEntity.java` (주석만)

```diff
@@ -76,7 +76,7 @@ class JournalLineEntity {
         return amount;
     }
 
-    // 레슨 3a 에서 계정과목 테이블로 옮긴다. 그 전까지 값을 추가하면 V3 의 CHECK 도 새 마이그레이션으로 바꾼다
+    // 값을 추가하면 ledger_accounts 에 행을 넣는 마이그레이션도 함께 만든다 (JournalEntryRepositoryTest 가 둘을 비교한다)
     enum LedgerAccount {
         CASH,
         CUSTOMER_DEPOSIT
```

## 3. `ROADMAP.md`, `docs/changes/03a-double-entry.md`

- ROADMAP: ② ✅, 미뤄 둔 것 두 가지(보조원장 CHECK 일반화, 계정과목 행 변경 막기) 기록
- 레슨 정리 문서: 한눈에 보기, 2-2, 재현 → 수정, Q5·Q6

---

## 테스트 변경 (코드는 생략)

| 파일 | 바꾼 것 | 왜 |
|---|---|---|
| `JournalTableConstraintTest.java` | 없는 계정과목 거부 단언을 `ck_journal_lines_ledger_account` → `fk_journal_lines_ledger_account`로 | 막는 수단이 CHECK에서 외래 키로 바뀌었다 |
| `JournalTableConstraintTest.java` | 시드 두 행이 `CASH:ASSET:DEBIT`, `CUSTOMER_DEPOSIT:LIABILITY:CREDIT` | 방향이 틀리면 ④ 대사의 부호가 뒤집힌다 |
| `JournalTableConstraintTest.java` | 정의되지 않은 종류·방향 거부 | 각 CHECK |
| `JournalTableConstraintTest.java` | 자산이지만 대변이 정상인 차감 계정을 만들 수 있다 | 방향을 종류에 묶지 않은 이유 |
| `JournalEntryRepositoryTest.java` | `LedgerAccount` enum 값 = `ledger_accounts` 코드 | 한쪽만 추가하는 실수 |

## 재현 → 통과

- 테스트 먼저 작성: `ledger_accounts`가 없어 6개 실패 → V5 추가 후 통과
- 뮤테이션: enum에 `FEE_INCOME`만 추가 → 동기화 테스트 실패. 되돌림

## 서브 에이전트 검증

기존 데이터에서 외래 키 추가가 실패하지 않는 점, Flyway 트랜잭션, `ddl-auto` 영향 없음, 테스트 데이터 롤백, 시드 테스트가 방향 오류를 잡는 점, 이름·표기가 확인됐다. must-fix는 없었다.

| # | 지적 | 반영 |
|---|---|---|
| 1 | should-fix(나중): V3의 고객예금 계좌 CHECK가 계정 코드를 직접 적는다. 두 번째 보조원장 계정이 생기면 다시 만들어야 한다 | ROADMAP에 기록. "계좌 필요" 속성 + 복합 외래 키로 옮길 예정 |
| 2 | 줄이 붙은 계정의 `normal_side`·`account_type` UPDATE가 막히지 않는다 | ROADMAP에 기록(권한 레슨) |
| 3 | nit: 운영 규모에서 `ADD FOREIGN KEY`·`CREATE INDEX`가 쓰기를 막는다 | 레슨 문서에 `NOT VALID` + `VALIDATE`, `CONCURRENTLY` 기록 |
| 4 | nit: 차감 계정 테스트에 단언이 없다 | 저장된 방향 확인 추가 |
| 5 | nit: `@SuppressWarnings` 대신 `createNativeQuery(sql, String.class)` | 반영 |
| 6 | nit: enum 동기화 규칙이 V5와 엔티티 주석에 중복 | V5 쪽 삭제 |

## 바뀐 파일

```
 M ROADMAP.md
 M docs/changes/03a-double-entry.md
 M src/main/java/com/pocketbank/account/domain/JournalLineEntity.java
 M src/test/java/com/pocketbank/account/JournalTableConstraintTest.java
 M src/test/java/com/pocketbank/account/domain/JournalEntryRepositoryTest.java
?? docs/changes/03a-double-entry-2.md
?? src/main/resources/db/migration/V5__create_ledger_accounts.sql
```

## 남은 작업

- ③ Java 차대 검증 + JPA 경로에서 DB 위반 예외 종류 확인
- ④ 고객예금 계정 잔액 = 계좌 잔액 합계 대사

# 레슨 11c · ① 회계일은 현재 영업일만 (DB 트리거, 전표와 줄)

- 범위: 전표를 넣을 때, 그리고 전표에 줄을 넣을 때 회계일이 현재 영업일이 아니면 DB가 거부한다(V20). 마감 테이블은 ②, 마감 로직은 ③
- 상태: 푸시
- 사용자 추가 요청: 영업일 조회를 `SELECT INTO STRICT`로(행이 없으면 통과가 아니라 실패, Java `single()`과 같음). 기존 줄 보호 트리거가 커밋된 전표에 줄을 더하는 것까지 막는지 확인하고, 막고 있으면 더 만들지 않는다
- 사용자 결정(레슨 11c)
  - 마감은 영업일 전환 직후 같은 작업이 전날을 마감한다. 마감 기록이 없는 지난 영업일은 다음 실행이 따라잡는다
  - 마감 잔액은 계정과목별 일계 + 그날 거래가 있던 계좌별 마감 잔액
  - 마감 전 시산표(전표별 포함)가 맞지 않으면 마감하지 않고 ERROR 알림
  - "마감된 회계일에는 전표가 추가되지 않는다"는 DB 트리거로 강제: 회계일 = 현재 영업일. 지난 날 보정은 현재 영업일의 새 전표로

---

## 무엇을 막나

| 상황 | 없을 때 | 지금 |
|---|---|---|
| 운영자가 SQL로 지난 영업일(마감된 날) 회계일의 보정 전표를 넣음 | 들어간다. 이미 낸 마감 집계가 틀어진다 | `ck_journal_entry_accounting_date`로 거부. 보정은 현재 영업일의 새 전표로 |
| 운영자가 자정 무렵 SQL로 전표를 넣는 동안 전환 | 앱 밖 SQL은 영업일을 잠그지 않아 지난 영업일에 늦게 들어갈 수 있다 | 트리거가 영업일을 `FOR SHARE`로 읽어, 넣은 트랜잭션이 끝날 때까지 전환이 기다린다 |
| 앱 거래 | 이미 Java가 현재 영업일을 잠그고 넣는다 | 트리거는 같은 트랜잭션의 잠금을 다시 잡을 뿐(기다리지 않는다) |
| 운영자가 SQL로 지난 회계일 전표에 차대가 맞는 줄 한 쌍을 더함 | V10은 줄의 UPDATE·DELETE·TRUNCATE만 막고, V4 차대 검사는 맞는 쌍을 통과시켜 들어간다(재현으로 확인) | `ck_journal_line_accounting_date`로 거부 |
| `business_day` 행이 사라짐 | 비교가 NULL이 되어 모든 회계일이 통과 | `INTO STRICT`가 no_data_found(P0002)로 실패 |

## 운영 코드 diff

`V20`은 새 파일이다.

```diff
new file
--- /dev/null
+++ b/hyunsu/src/main/resources/db/migration/V20__check_journal_entry_accounting_date.sql
@@ -0,0 +1,43 @@
+-- 전표의 회계일은 현재 영업일이어야 한다. 지난 영업일은 마감됐거나 마감 중이라 전표를 더하면 마감 집계가 틀어진다
+-- 보정은 현재 영업일의 새 전표(역분개 등)로 한다. 앱 밖에서 넣는 SQL 도 같다
+-- 현재 영업일을 FOR SHARE 로 읽어 영업일 전환(테이블 EXCLUSIVE 잠금)과 엇갈리지 않는다
+-- 현재 영업일 행이 없으면 STRICT 가 실패시킨다. STRICT 가 없으면 값이 NULL 이라 비교도 NULL 이 되어 그냥 통과한다
+-- 회계일이 비었으면 NOT NULL 이 거부하도록 넘긴다(제약 검사는 BEFORE 트리거 뒤에 돈다)
+CREATE FUNCTION check_journal_entry_accounting_date() RETURNS TRIGGER AS $$
+DECLARE
+    v_business_date DATE;
+BEGIN
+    SELECT business_date INTO STRICT v_business_date FROM business_day FOR SHARE;
+    IF NEW.accounting_date <> v_business_date THEN
+        RAISE EXCEPTION 'ck_journal_entry_accounting_date: accounting date % is not the current business date %',
+            NEW.accounting_date, v_business_date
+            USING ERRCODE = 'check_violation';
+    END IF;
+    RETURN NEW;
+END;
+$$ LANGUAGE plpgsql;
+
+CREATE TRIGGER ck_journal_entry_accounting_date
+    BEFORE INSERT ON journal_entries
+    FOR EACH ROW EXECUTE FUNCTION check_journal_entry_accounting_date();
+
+-- 줄도 같은 규칙이다. 차대가 맞는 줄 한 쌍은 V4 차대 검사를 지나, 지난 회계일 전표에 더하면 마감 집계가 틀어진다
+-- 전표가 없으면 외래 키가 거부하도록 넘긴다
+CREATE FUNCTION check_journal_line_accounting_date() RETURNS TRIGGER AS $$
+DECLARE
+    v_business_date DATE;
+BEGIN
+    SELECT business_date INTO STRICT v_business_date FROM business_day FOR SHARE;
+    IF EXISTS (SELECT 1 FROM journal_entries
+               WHERE id = NEW.journal_entry_id AND accounting_date <> v_business_date) THEN
+        RAISE EXCEPTION 'ck_journal_line_accounting_date: journal entry % is not on the current business date %',
+            NEW.journal_entry_id, v_business_date
+            USING ERRCODE = 'check_violation';
+    END IF;
+    RETURN NEW;
+END;
+$$ LANGUAGE plpgsql;
+
+CREATE TRIGGER ck_journal_line_accounting_date
+    BEFORE INSERT ON journal_lines
+    FOR EACH ROW EXECUTE FUNCTION check_journal_line_accounting_date();
```

- BEFORE ROW 트리거: `NEW.accounting_date`를 봐야 하고 행을 쓰기 전에 거부한다. NOT NULL 같은 제약 검사는 BEFORE 트리거 뒤에 돌아서, 회계일이 비면 트리거는 넘기고 NOT NULL이 거부한다
- 데드락 없음: 앱 순서는 멱등 → 계좌 → business_day(Java `FOR SHARE`) → INSERT(트리거가 같은 잠금을 다시)다. 전환은 business_day만 잡는다
- CHECK는 다른 테이블을 못 보고 FK는 "현재 값과 같다"를 표현하지 못해 트리거다
- 줄 트리거는 부모 전표가 없으면 넘겨 외래 키(`fk_journal_lines_journal_entry`)가 거부하게 한다. 부모 전표의 회계일은 V10이 UPDATE를 막아 잠그지 않고 읽어도 된다
- 회계일 비교는 `<>`로 둔다. NULL이면 IF를 건너뛰어 NOT NULL이 거부한다(`IS DISTINCT FROM`이면 트리거 오류가 먼저 난다)

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `BusinessCalendarTableTest` | 현재 영업일 ±1일 회계일은 거부(재현). 영업일이 바뀐 뒤 지난 회계일 전표에 줄 한 쌍을 더하면 거부(재현). 현재 영업일 행이 없으면 전표도 줄도 P0002로 실패(재현). "회계일 없이 넣으면 거부"는 NOT NULL 메시지로 좁힘(트리거 이름에도 `accounting_date`가 들어 있어 트리거 오류로도 통과할 수 있었다) |
| `BusinessCalendarTest` | SQL로 전표를 넣은 트랜잭션이 끝나기 전에는 전환이 기다린다(트리거의 `FOR SHARE`) |
| `JournalCommitTest` | 현재 영업일로 전표를 만들고, 오류 코드(`23514`)에 더해 트리거 이름 `ck_journal_entry_balanced`까지 단언 |
| `JournalEntryRepositoryTest` | 준비에서 현재 영업일을 `DAY`로(롤백됨) |
| `TransactionHistoryQueryTest` | 역분개 회계일을 오늘 달력 날짜 대신 현재 영업일로 |
| `AppDbRolePrivilegeTest`, `JournalTableConstraintTest`, `AccountServiceTest`, `LedgerReconciliationTest`, `TrialBalanceTest`, `BusinessCalendarTableTest` | SQL INSERT의 회계일 `CURRENT_DATE` → `(SELECT business_date FROM business_day)` (12곳, 11b에서 미룬 것) |

## 재현 → 수정

| 테스트 | 수정 전 | 수정 후 |
|---|---|---|
| `현재_영업일이_아닌_회계일의_전표는_DB가_거부한다` (±1일) | 2개 실패("Expecting code to raise a throwable") | 통과 |
| `SQL로_전표를_넣은_거래가_끝나기_전에는_영업일_전환이_기다린다` | — | 통과. 변이(트리거의 `FOR SHARE` 제거)로 실패 확인 |
| `영업일이_바뀐_뒤에는_지난_회계일_전표에_줄을_더할_수_없다` | 실패(줄 한 쌍이 그대로 들어감) | 통과 |
| `현재_영업일이_없으면_전표를_받지_않는다` | 실패(STRICT 없이 통과) | 통과 |
| `현재_영업일이_없으면_전표에_줄을_더하지_않는다` | — | 통과. 변이(줄 트리거의 `STRICT` 제거)로 실패 확인 |

**거짓 통과 하나를 찾았다**: `JournalCommitTest.JPA_트랜잭션에서_DB_차대_검사에_걸리면_커밋할_때_예외가_난다`는 고정 날짜 전표가 V20에 flush 단계에서 먼저 걸려도 통과하고 있었다. 새 트리거도 같은 `23514`(check_violation)를 내고, 테스트는 오류 코드만 봤다. 현재 영업일로 만들고 트리거 이름까지 단언하게 고쳤다. `TransactionHistoryQueryTest`도 오늘(금)이 마침 현재 영업일이라 통과했을 뿐 주말이면 실패했다.

## 검증

- `./gradlew check` 종료 코드 0, 테스트 507개 통과
- 서브 에이전트 리뷰 1차(읽기 전용, 전표 트리거)
  - MUST FIX: 없음
  - SHOULD IMPROVE(모두 반영): NOT NULL 단언을 메시지로 좁힘, 트리거 `FOR SHARE`를 지키는 테스트, 날짜를 `DAY` 상수 하나로
  - ALTERNATIVE: `SELECT … INTO STRICT`(사용자 요청으로 2차에서 반영), `JournalCommitTest`를 `assertViolates` 한 줄로
  - DEFER: 한 행 `FOR SHARE` 집중(MultiXact)은 Java 때부터의 설계
  - KEEP: BEFORE ROW, 잠금 두 번·데드락 없음, 앱 계정 권한(V17·V19), replica 주입·정리와 무관, 운영 경로는 AccountService 네 곳뿐, 다른 `23514`만 보는 단언 없음

- 서브 에이전트 리뷰 2차(STRICT, 줄 트리거)
  - MUST FIX: 없음
  - SHOULD IMPROVE(모두 반영): V20 주석의 "통과하던 구멍"(이력 표현)을 함정 서술로, STRICT 테스트를 메시지 대신 SQLSTATE `P0002`로
  - ALTERNATIVE: 회계일이 틀린 전표는 줄 트리거나 V4(줄 없는 전표 거부)로도 막혀 전표 트리거를 지울 수 있다. 실패가 INSERT 때 이름 있는 오류로 나고, V4에 기대지 않고, 헤더만 넣어도 영업일 잠금을 잡아 유지. DB가 회계일을 채우는 방식은 V18(빠뜨린 값을 조용히 채우지 않는다)과 맞지 않음
  - DEFER: 다른 트랜잭션이 오늘 커밋된 전표에 차대가 맞는 줄 한 쌍을 덧붙이는 경우. 지난 날 마감 집계는 지켜지고 시산표도 맞지만 계좌 잔액이 안 바뀌어 대사가 잡는다. 후보는 헤더에 `line_count`를 두고 V4 지연 검사에서 줄 수를 함께 보는 것(헤더는 V10으로 못 바꾼다). `xmin` 비교는 세이브포인트에서 오탐이라 비권장
  - KEEP: PL/pgSQL 동작, 잠금 순서·데드락 없음(트리거의 `FOR SHARE`는 같은 트랜잭션 잠금), 지난 회계일 전표에 줄을 더하는 운영·테스트 경로 없음(grep), 앱 오류 매핑 불필요(앱은 같은 트랜잭션에서 읽은 값을 넣는다)

## 바뀐 파일

- `src/main/resources/db/migration/V20__check_journal_entry_accounting_date.sql` (새 파일)
- 테스트 10개(위 표)
- `docs/changes/11c-closing-1.md`, `ROADMAP.md`

## 남은 작업

- ② 마감 테이블(마감 기록, 계정과목별 일계, 계좌별 마감 잔액)
- ③ 마감 로직(시산표 확인, 전환 직후 실행, 따라잡기)
- 11b에서 미룬 취소 기간(당일만)을 회계일 기준으로 바꿀지
- 오늘 커밋된 전표에 줄 한 쌍을 덧붙이는 경우(위 DEFER, `line_count`)

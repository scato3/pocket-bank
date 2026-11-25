# 레슨 3a · ① DB 차대 일치

- 범위: 전표마다 차변 합계 = 대변 합계를 DB가 커밋 직전에 검사한다. 계정과목 테이블은 ②, Java 검증은 ③
- 검증: `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 87개 통과. 검증 지적 반영 후 해당 테스트 클래스 다시 통과

---

## 1. `src/main/resources/db/migration/V4__check_journal_entry_balanced.sql` (새 파일)

```diff
+-- 전표마다 차변 합계 = 대변 합계를 DB 가 지킨다. 앱 검증(레슨 3a ③)과 별개로, 앱 버그·수동 SQL 실수를 막는 마지막 방어선이다
+-- 여러 줄에 걸친 규칙이라 행 단위 CHECK 로는 못 막는다. 그래서 트리거로 전표 전체를 다시 계산한다
+-- 헤더와 줄은 서로 다른 문장으로 들어와서 중간에는 항상 어긋나 있다. 그래서 커밋 직전에 검사한다(DEFERRABLE INITIALLY DEFERRED)
+-- 막지 못하는 것: TRUNCATE(행 트리거가 돌지 않는다), 테이블 소유자의 DISABLE TRIGGER. 실수가 아닌 의도적 우회는 권한으로 막는다
+
+CREATE FUNCTION check_journal_entry_balanced(p_entry_id BIGINT) RETURNS VOID AS $$
+DECLARE
+    v_line_count BIGINT;
+    v_debit NUMERIC;
+    v_credit NUMERIC;
+BEGIN
+    -- 같은 트랜잭션에서 전표까지 지웠으면 검사할 전표가 없다
+    IF NOT EXISTS (SELECT 1 FROM journal_entries WHERE id = p_entry_id) THEN
+        RETURN;
+    END IF;
+
+    SELECT COUNT(*),
+           COALESCE(SUM(amount) FILTER (WHERE side = 'DEBIT'), 0),
+           COALESCE(SUM(amount) FILTER (WHERE side = 'CREDIT'), 0)
+      INTO v_line_count, v_debit, v_credit
+      FROM journal_lines
+     WHERE journal_entry_id = p_entry_id;
+
+    -- 줄이 없으면 차변·대변이 둘 다 0 이라 합계 비교만으로는 통과한다
+    IF v_line_count = 0 OR v_debit <> v_credit THEN
+        RAISE EXCEPTION 'ck_journal_entry_balanced: journal entry % is not balanced (lines %, debit %, credit %)',
+            p_entry_id, v_line_count, v_debit, v_credit
+            USING ERRCODE = 'check_violation';
+    END IF;
+END;
+$$ LANGUAGE plpgsql;
+
+CREATE FUNCTION check_journal_entry_balanced_trigger() RETURNS TRIGGER AS $$
+BEGIN
+    IF TG_TABLE_NAME = 'journal_entries' THEN
+        PERFORM check_journal_entry_balanced(NEW.id);
+    ELSE
+        -- 줄의 전표를 바꾸는 UPDATE 는 옮겨 간 전표와 남은 전표를 둘 다 본다
+        IF TG_OP IN ('UPDATE', 'DELETE') THEN
+            PERFORM check_journal_entry_balanced(OLD.journal_entry_id);
+        END IF;
+        IF TG_OP IN ('INSERT', 'UPDATE') THEN
+            PERFORM check_journal_entry_balanced(NEW.journal_entry_id);
+        END IF;
+    END IF;
+    RETURN NULL;
+END;
+$$ LANGUAGE plpgsql;
+
+-- 줄 단위로 실행되어 줄이 n개인 전표는 커밋 때 n번 계산된다. 전표당 줄이 몇 개뿐이라 그대로 둔다
+CREATE CONSTRAINT TRIGGER ck_journal_entry_balanced_lines
+    AFTER INSERT OR UPDATE OR DELETE ON journal_lines
+    DEFERRABLE INITIALLY DEFERRED
+    FOR EACH ROW EXECUTE FUNCTION check_journal_entry_balanced_trigger();
+
+-- 줄 없이 헤더만 넣으면 줄 트리거가 실행되지 않으므로 헤더에도 건다
+CREATE CONSTRAINT TRIGGER ck_journal_entry_balanced_entries
+    AFTER INSERT ON journal_entries
+    DEFERRABLE INITIALLY DEFERRED
+    FOR EACH ROW EXECUTE FUNCTION check_journal_entry_balanced_trigger();
```

- 검사 함수와 트리거 함수를 나눴다. 줄의 전표를 바꾸는 UPDATE는 옛 전표와 새 전표를 둘 다 검사해야 해서다
- 오류는 SQLSTATE `check_violation`으로 낸다. Spring이 `DataIntegrityViolationException`으로 바꾼다(`@JdbcTest` 경로에서 확인. JPA 경로는 ③에서 확인)
- 메시지 앞에 `ck_journal_entry_balanced`를 붙여 테스트와 로그에서 찾을 수 있게 했다. 실제 제약 이름은 아니다. `SET CONSTRAINTS`에는 트리거 이름 두 개를 쓴다

## 2. `ROADMAP.md`, `docs/changes/03a-double-entry.md`

- ROADMAP: 3a를 🟡로, 진행 목록(① DB 차대 일치 ✅, ② 계정과목 테이블, ③ Java 차대 검증, ④ 대사) 추가
- 레슨 정리 문서 `03a-double-entry.md` 새로 작성

---

## 테스트 변경 (코드는 생략)

| 파일 | 바꾼 것 | 왜 |
|---|---|---|
| `JournalTableConstraintTest.java` | 차대 같은 전표 통과 | 정상 입금이 막히지 않는지 |
| `JournalTableConstraintTest.java` | 차변 1000 / 대변 900, 차변만 1줄, 줄 없는 헤더 → `ck_journal_entry_balanced` | 금액 불일치, 짝 없는 줄, 빈 전표 |
| `JournalTableConstraintTest.java` | 맞춘 전표의 대변 금액을 900으로 UPDATE → 거부 | INSERT 뒤 수정으로 어긋나는 경우 |
| `JournalTableConstraintTest.java` | 줄과 전표를 함께 지우면 통과 | 테스트 정리(`CommittedAccounts`)가 막히지 않는지 |
| `JournalTableConstraintTest.java` | 테스트 트랜잭션 밖에서 실제 커밋 → 거부, 남은 전표 0건 | 검사 시점을 당긴 다른 테스트와 달리 운영과 같은 커밋 경로 |

## 재현 → 통과

- 테스트 먼저 작성: 거부를 기대하는 5개가 실패(어긋난 전표가 그대로 저장, 실제 커밋도 성공) → V4 추가 후 통과
- 테스트 실수: `SET CONSTRAINTS ... IMMEDIATE`가 트랜잭션 끝까지 남아 이후 UPDATE·DELETE가 문장마다 검사됨 → 검사 뒤 `DEFERRED`로 되돌림
- 뮤테이션(각각 해당 테스트 실패 후 되돌림): 줄 0개 조건 제거 → 빈 헤더 통과 / 전표 삭제 가드 제거 → 줄·전표 함께 삭제가 실패 / `NOT DEFERRABLE` → 17개 전부 실패 / 헤더 트리거 제거 → 빈 헤더 통과 / 줄 트리거의 UPDATE 제거 → 금액 UPDATE 통과

## 서브 에이전트 검증

전표 id·차대 구분·금액 UPDATE(옛 전표·새 전표 둘 다 검사), 헤더 DELETE(외래 키가 막음), JPA 저장 순서, 테스트 정리, 기존 테스트에 어긋난 전표를 커밋하는 곳이 없다는 점, `ddl-auto: validate`가 함수·트리거를 무시한다는 점이 확인됐다. must-fix는 없었다.

| # | 지적 | 반영 |
|---|---|---|
| 1 | should-fix: JPA 트랜잭션에서는 위반이 커밋 때 터지고, 그때 예외 종류는 확인 안 함 | ③ Java 차대 검증 묶음에서 확인하도록 ROADMAP에 적음 |
| 2 | 범위 밖: `TRUNCATE`, `DISABLE TRIGGER`, `session_replication_role`은 못 막는다 | V4 주석과 레슨 문서에 기록 |
| 3 | nit: 같은 전표 줄을 두 트랜잭션이 동시에 지우면 빈 전표가 남을 수 있다 | 앱은 줄을 지우지 않아 변경 없음. 레슨 문서에 기록 |
| 4 | nit: "줄은 한 문장에 하나씩" 표현이 부정확 | "헤더와 줄은 서로 다른 문장으로 들어와서"로 고침 |
| 5 | nit: `RAISE ... CONSTRAINT = '...'`는 실제 제약 이름이 아니다 | 옵션 제거. 메시지 접두어만 남김 |
| 6 | nit: 테스트의 `SET CONSTRAINTS ALL DEFERRED`가 다른 제약까지 미룬다 | 트리거 이름 두 개로 좁힘 |
| 7 | nit: 오류 메시지에 금액이 들어간다 | 변경 없음. 개인정보가 아니고 원인 파악에 필요하다 |

## 바뀐 파일

```
 M ROADMAP.md
 M src/test/java/com/pocketbank/account/JournalTableConstraintTest.java
?? docs/changes/03a-double-entry-1.md
?? docs/changes/03a-double-entry.md
?? src/main/resources/db/migration/V4__check_journal_entry_balanced.sql
```

## 남은 작업

- ② 계정과목 테이블
- ③ Java 차대 검증 + JPA 경로에서 DB 위반 예외 종류 확인
- ④ 고객예금 계정 잔액 = 계좌 잔액 합계 대사

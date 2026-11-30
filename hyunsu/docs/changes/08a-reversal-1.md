# 레슨 8a · ① 역분개 스키마와 원장 append-only 트리거

- 범위: V10(원전표 `status`, `reversal_of`, 전표 종류 `REVERSAL`, append-only 트리거), 테스트 정리의 트리거 우회, 원장을 고치던 기존 테스트 정리
- 상태: 커밋 전
- 사용자 결정(레슨 8a 시작 때): 입금·출금·이체를 **당일(한국 날짜)만 전액** 취소 / 취소는 **역분개 전표 + 원전표 상태 컬럼** / append-only는 **트리거와 계정 권한 분리 둘 다**(권한 분리는 ②) / 이체 취소는 그날 **한도를 돌려준다**(④)
- 파일: 마이그레이션 V10, 테스트 3개(`JournalTableConstraintTest`, `JournalCommitTest`, `TestAccounts`)

---

## 설계 선택

1. **문제:** 잘못된 거래를 취소할 때 원래 기록을 고치거나 지우면 이력이 사라진다. 지금 V4 차대 트리거는 고친 뒤의 차대만 다시 볼 뿐이라, 차대가 맞는 수정·삭제는 막지 못한다. 앱 계정이 테이블 소유자라 권한으로도 막히지 않는다.
2. **추천(구현, 사용자 결정):**
   - 취소는 차대를 뒤집은 **역분개 전표**를 새로 쓴다. 역분개는 `reversal_of`로 원전표를 가리키고, `UNIQUE`라 한 거래는 한 번만 취소된다(동시 취소 2건 중 1건은 DB가 막는다).
   - 원전표에는 `status`(POSTED/REVERSED)를 둔다. 원장에서 허용하는 **유일한 UPDATE**가 POSTED → REVERSED다.
   - **트리거**: 줄은 UPDATE·DELETE·TRUNCATE를 모두 거부. 전표는 DELETE·TRUNCATE 거부, UPDATE는 "status만 POSTED → REVERSED, 나머지 컬럼 그대로"일 때만 통과.
3. **다른 방식**

| 방식 | 장점 | 단점 / 판단 |
|---|---|---|
| 역분개 전표만(원전표 상태 컬럼 없음) | 원장에 UPDATE가 전혀 없다 | "취소됐나"를 알려면 역분개가 있는지 조인해 본다. 사용자는 상태 컬럼을 골랐다(조회·한도 계산이 쉽다) |
| 계정 권한만(트리거 없음) | 트리거 비용이 없고 운영 표준에 가깝다 | 소유자·superuser로 접속하면 못 막는다 → 사용자는 둘 다 골랐다 |
| 트리거만 | 계정 하나로 끝난다 | superuser는 트리거를 끌 수 있다(아래 테스트 정리가 바로 그 방법). 그래서 ②에서 운영 계정을 superuser가 아니게 하고 권한을 좁힌다 |

4. **바꿀 시점:** 정정(취소 + 올바른 새 거래)이나 부분 취소가 생기면 `reversal_of`의 UNIQUE를 다시 본다. 원장 보관 기간이 정해지면 보관·아카이브용 계정만 TRUNCATE·DELETE를 하도록 별도 절차를 둔다.

```diff
diff --git a/hyunsu/src/main/resources/db/migration/V10__journal_reversal_and_append_only.sql b/hyunsu/src/main/resources/db/migration/V10__journal_reversal_and_append_only.sql
new file mode 100644
--- /dev/null
+++ b/hyunsu/src/main/resources/db/migration/V10__journal_reversal_and_append_only.sql
+-- 거래 취소(역분개)와 원장 추가 전용(append-only). 레슨 8a 사용자 결정: 역분개 전표 + 원전표 상태 컬럼, 트리거와 계정 권한 둘 다
+-- 적용된 V3·V4·V7 은 고치지 않는다(Flyway 체크섬이 바뀌어 기존 DB 에서 앱이 시작되지 않는다)
+
+-- 원전표 상태. 취소되면 REVERSED 로 바뀐다. 원장에서 허용하는 유일한 UPDATE 다(아래 트리거)
+ALTER TABLE journal_entries
+    ADD COLUMN status VARCHAR(20) NOT NULL DEFAULT 'POSTED';
+ALTER TABLE journal_entries
+    ADD CONSTRAINT ck_journal_entries_status CHECK (status IN ('POSTED', 'REVERSED'));
+
+-- 역분개 전표가 뒤집은 원전표. UNIQUE 라 한 거래는 한 번만 취소된다(동시 취소 2건이 와도 하나는 여기서 막힌다)
+ALTER TABLE journal_entries
+    ADD COLUMN reversal_of BIGINT;
+ALTER TABLE journal_entries
+    ADD CONSTRAINT fk_journal_entries_reversal_of FOREIGN KEY (reversal_of) REFERENCES journal_entries (id);
+ALTER TABLE journal_entries
+    ADD CONSTRAINT uq_journal_entries_reversal_of UNIQUE (reversal_of);
+
+ALTER TABLE journal_entries DROP CONSTRAINT ck_journal_entries_entry_type;
+ALTER TABLE journal_entries
+    ADD CONSTRAINT ck_journal_entries_entry_type
+        CHECK (entry_type IN ('DEPOSIT', 'WITHDRAWAL', 'TRANSFER', 'REVERSAL'));
+-- 역분개 전표만 원전표를 가리키고, 역분개 전표는 반드시 가리킨다
+ALTER TABLE journal_entries
+    ADD CONSTRAINT ck_journal_entries_reversal_of CHECK ((entry_type = 'REVERSAL') = (reversal_of IS NOT NULL));
+-- 역분개를 다시 취소하지 않는다. 잘못 취소했으면 원거래를 새로 한다
+ALTER TABLE journal_entries
+    ADD CONSTRAINT ck_journal_entries_reversal_not_reversed CHECK (entry_type <> 'REVERSAL' OR status = 'POSTED');
+
+-- 원장은 추가만 한다. V4 차대 트리거는 고친 뒤의 차대만 다시 볼 뿐이라, 차대가 맞는 수정·삭제는 막지 못했다
+-- 전표에서 허용하는 변경은 상태 POSTED → REVERSED 하나뿐이고, 다른 컬럼은 그대로여야 한다
+-- 함정: superuser 는 session_replication_role = replica 로 트리거를 끌 수 있다. 테스트 정리만 그렇게 지우고(TestAccounts),
+-- 운영 앱 계정은 superuser 가 아니어야 하며 원장 권한도 SELECT·INSERT(전표는 status UPDATE)로 좁힌다(레슨 8a ②)
+CREATE FUNCTION reject_journal_change() RETURNS TRIGGER AS $$
+BEGIN
+    -- IF 를 둘로 나눈다. 한 조건에 함께 쓰자 journal_lines 의 UPDATE·DELETE 가 append-only 오류가 아니라
+    -- BadSqlGrammarException 으로 실패했다(확인: 테스트). journal_lines 에 없는 OLD.status 를 조건에서 찾다 실패한 것으로 본다
+    IF TG_TABLE_NAME = 'journal_entries' AND TG_OP = 'UPDATE' THEN
+        -- status 를 뺀 나머지 컬럼이 모두 같아야 한다. 컬럼을 하나씩 비교하면 나중에 더한 컬럼은 고칠 수 있게 남는다
+        IF OLD.status = 'POSTED' AND NEW.status = 'REVERSED'
+            AND to_jsonb(NEW) - 'status' = to_jsonb(OLD) - 'status' THEN
+            RETURN NEW;
+        END IF;
+    END IF;
+    RAISE EXCEPTION 'journal_append_only: % on % is not allowed', TG_OP, TG_TABLE_NAME
+        USING ERRCODE = 'restrict_violation';
+END;
+$$ LANGUAGE plpgsql;
+
+CREATE TRIGGER journal_lines_append_only
+    BEFORE UPDATE OR DELETE ON journal_lines
+    FOR EACH ROW EXECUTE FUNCTION reject_journal_change();
+
+CREATE TRIGGER journal_entries_append_only
+    BEFORE UPDATE OR DELETE ON journal_entries
+    FOR EACH ROW EXECUTE FUNCTION reject_journal_change();
+
+-- TRUNCATE 는 행 트리거가 돌지 않아 따로 막는다
+CREATE TRIGGER journal_lines_no_truncate
+    BEFORE TRUNCATE ON journal_lines
+    FOR EACH STATEMENT EXECUTE FUNCTION reject_journal_change();
+
+CREATE TRIGGER journal_entries_no_truncate
+    BEFORE TRUNCATE ON journal_entries
+    FOR EACH STATEMENT EXECUTE FUNCTION reject_journal_change();
```

## 재현 → 수정

| 재현 (실패) | 수정 | 결과 |
|---|---|---|
| 원장 줄 UPDATE·DELETE, `TRUNCATE journal_lines`가 **모두 성공**(전표 DELETE는 외래 키 때문에만 실패). `status`·`reversal_of` 컬럼 없음 | V10 | 통과 |
| 트리거를 한 조건(`TG_TABLE_NAME = 'journal_entries' AND … AND OLD.status = …`)으로 쓰자 줄 UPDATE·DELETE가 append-only 오류가 아니라 `BadSqlGrammarException`으로 실패 | `IF`를 둘로 나눔(전표 UPDATE일 때만 `OLD.status`를 본다) | 통과. 원인은 줄 테이블에 없는 `OLD.status`를 조건에서 찾다 실패한 것으로 본다(PG 오류 문구는 결과 파일에 남지 않아 확인 안 함) |
| 테스트 정리(`TestAccounts.delete`)가 `journal_append_only: DELETE on journal_lines is not allowed`로 막힘(우회를 빼고 돌려 확인) | 정리 트랜잭션 안에서만 `SET LOCAL session_replication_role = replica`(superuser 전용)로 트리거를 끄고 줄·전표를 지운 뒤, `origin`으로 되돌려 계좌를 지운다 | 통과. 계좌를 지울 때 외래 키가 다시 켜져 남은 줄을 잡는다 |

**잘못 적었다가 고친 것:** 처음에는 "`restrict_violation`(23001)은 Spring이 `BadSqlGrammarException`으로 바꿔 `check_violation`을 쓴다"고 주석을 달았다. 서브 에이전트가 의심해 IF를 나눈 상태에서 다시 `restrict_violation`으로 돌려 보니 **30개 테스트가 모두 `DataIntegrityViolationException`으로 통과**했다. 앞의 관찰은 한 조건 IF 문제와 섞인 것이었다. 의미가 맞는 `restrict_violation`으로 되돌리고 주석을 지웠다.

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `JournalTableConstraintTest` | 지움: "금액을 고치면 차대 검사에 걸린다", "줄과 전표를 함께 지우면 통과한다"(고치기·지우기 자체가 막혀 닿을 수 없는 경로). 추가: 줄 고치기·지우기·비우기 거부, 전표 지우기 거부, 종류·시각 고치기 거부(2), POSTED → REVERSED만 허용·되돌리기 거부, 취소하면서 다른 컬럼 고치기 거부, 이미 취소된 전표 다시 바꾸기 거부, 새 전표는 POSTED, 역분개는 원전표를 가리켜야 함·역분개가 아니면 가리킬 수 없음·원전표 하나에 하나만, 역분개는 다시 취소 불가 |
| `JournalCommitTest` | 차대 어긋남을 만들 때 금액 UPDATE 대신 줄을 하나 더 INSERT(고치기가 막혀서). `TRUNCATE journal_entries CASCADE` 거부 테스트(새 트랜잭션에서, 결과와 상관없이 롤백) |
| `TestAccounts.delete` | 정리 트랜잭션 안에서만 트리거를 끄고 지운 뒤 다시 켜고 계좌를 지운다 |

- PostgreSQL은 트랜잭션 안에서 문장 하나가 실패하면 뒤 문장을 모두 거부한다. 그래서 실패를 두 번 확인하던 테스트는 나눴다.
- `TRUNCATE journal_entries CASCADE`를 같은 클래스에서 돌리자 `@BeforeEach`가 넣은 전표의 지연 트리거가 남아 "pending trigger events"로 다른 이유로 실패했다. `@BeforeEach`가 없는 `JournalCommitTest`로 옮겼다.

## 검증

- **`./gradlew check --rerun-tasks`:** 종료 코드 0, 테스트 287개 통과

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 트리거 주석의 원인 설명(단락 평가)과 `restrict_violation` 주석이 사실과 다르다 | 재실험으로 `restrict_violation`이 정상임을 확인, 주석을 확인한 사실만으로 고침 |
| SHOULD IMPROVE | 컬럼을 하나씩 비교하면 나중에 더한 컬럼은 UPDATE가 열린 채 남는다 | `to_jsonb(NEW) - 'status' = to_jsonb(OLD) - 'status'` |
| SHOULD IMPROVE | replica 모드는 외래 키도 꺼 정리 버그가 고아 줄을 조용히 남길 수 있다 | 계좌를 지우기 전에 `origin`으로 되돌림 |
| SHOULD IMPROVE | 다른 컬럼과 함께 바꾸기, REVERSED → REVERSED, 전표 TRUNCATE 테스트가 없다 | 추가 |
| DEFER | 역분개의 역분개(REVERSAL을 가리키는 REVERSAL), "역분개가 있으면 원전표가 REVERSED" 짝 맞춤은 여러 행 규칙이라 스키마가 못 막는다 | ③·④ 도메인·서비스에서. `CHECK (reversal_of <> id)`는 INSERT 때 id를 몰라 닿을 수 없어 두지 않았다 |
| DEFER | 운영 계정은 superuser가 아니어야 하고 `session_replication_role` SET 권한도 없어야 한다 | ② |
| DEFER | 엔티티에 `status`를 매핑할 때 NULL로 INSERT하지 않게(기본값이 안 들어간다) | ③ |
| KEEP | UNIQUE(reversal_of)는 NULL 여러 개 허용, 새 컬럼을 매핑하지 않아도 `ddl-auto: validate` 통과, V4와 충돌 없음, 지운 두 테스트의 경로는 이제 정상 권한으로 닿지 않아 손실 없음 | — |

## 바뀐 파일

```
 M ROADMAP.md
 M src/test/java/com/pocketbank/TestAccounts.java
 M src/test/java/com/pocketbank/account/JournalTableConstraintTest.java
 M src/test/java/com/pocketbank/account/domain/JournalCommitTest.java
?? docs/changes/08a-reversal-1.md
?? docs/changes/08a-reversal.md
?? src/main/resources/db/migration/V10__journal_reversal_and_append_only.sql
```

## 남은 작업

② 계정 권한 분리(Flyway 소유자 계정과 앱 계정, compose·Testcontainers·설정) → ③ 역분개 도메인 → ④ 취소 서비스(당일·잔액·동시 취소·한도 복원) → ⑤ 취소 HTTP API

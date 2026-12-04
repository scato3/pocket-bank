# 레슨 11b · ③-b 회계일 DB 기본값 삭제

- 범위: V18로 `journal_entries.accounting_date`의 기본값과 `current_business_date()` 함수를 지운다. SQL로 전표를 직접 넣는 테스트가 회계일을 쓰게 한다
- 상태: 커밋 전
- 사용자 결정: 기본값을 지운다. 회계일은 읽는 시점을 잠금으로 맞춰야 하는 값이라 잠금 없이 채우는 기본값을 두지 않는다. V12 `public_id` 기본값은 무작위 값이라 언제 채워져도 무해해서 그대로 둔다

---

## 무엇을 막나

| 상황 | 기본값이 있으면 | 지금 |
|---|---|---|
| 운영자가 자정 무렵 SQL로 보정 전표를 넣으며 회계일을 빠뜨림 | 잠금 없이 현재 영업일로 조용히 채워, 전환과 엇갈리면 넘어간 영업일 장부에 들어간다 | NOT NULL로 바로 실패. 회계일을 사람이 정해 넣어야 한다 |
| 코드가 회계일을 빠뜨림 | (엔티티 매핑 뒤로는 Hibernate가 값을 넣어 기본값은 원래 쓰이지 않는다) | 엔티티 검사 + NOT NULL |

## 운영 코드 diff

`V18__drop_accounting_date_default.sql`은 새 파일이다.

```diff
diff --git a/hyunsu/src/main/resources/db/migration/V18__drop_accounting_date_default.sql b/hyunsu/src/main/resources/db/migration/V18__drop_accounting_date_default.sql
new file mode 100644
index 0000000..3a6646b
--- /dev/null
+++ b/hyunsu/src/main/resources/db/migration/V18__drop_accounting_date_default.sql
@@ -0,0 +1,6 @@
+-- 회계일은 거래가 현재 영업일을 공유 잠금으로 읽어 넣는다. 기본값은 잠금 없이 읽어 자정 전환과 엇갈리고,
+-- 값을 빠뜨린 코드·수동 SQL 을 조용히 채운다. 지우면 빠뜨린 INSERT 는 NOT NULL 로 바로 실패한다
+ALTER TABLE journal_entries
+    ALTER COLUMN accounting_date DROP DEFAULT;
+
+DROP FUNCTION current_business_date();
```

- 순서: 기본값 식이 함수에 의존(pg_depend)해서 `DROP DEFAULT`가 먼저다. `CASCADE`·`IF EXISTS`를 쓰지 않아 모르는 의존 객체가 있으면 조용히 지우지 않고 실패한다
- V16의 권한 주석("기본값 함수가 앱 계정 권한으로 business_day 를 읽는다")은 이제 사실이 아니다. 적용된 마이그레이션이라 고치지 않는다. 앱 계정의 `business_day` SELECT는 `BusinessCalendar`가 계속 쓴다

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `BusinessCalendarTableTest` | "새 전표는 기본값으로 현재 영업일" 테스트를 "회계일 없이 넣으면 DB가 거부하고 기본값 함수가 없다"로 바꿈. 트리거 테스트의 INSERT에 회계일 추가 |
| `AppDbRolePrivilegeTest`, `JournalEntryRepositoryTest`, `JournalTableConstraintTest`, `JournalCommitTest`, `TrialBalanceTest`, `AccountServiceTest`, `LedgerReconciliationTest` | SQL INSERT에 `accounting_date` 컬럼과 `CURRENT_DATE` 추가(12곳, 기계적) |

## 재현 → 수정

| 테스트 | 수정 전 | 수정 후 |
|---|---|---|
| `회계일_없이_넣은_전표는_DB가_거부한다` | 실패("Expecting code to raise a throwable": 기본값이 채움) | 통과 |

- 처음엔 거부 단언 뒤에 함수 확인 쿼리를 두어 `25P02 current transaction is aborted`로 실패했다. 거부된 INSERT는 트랜잭션을 망가뜨리므로 함수 확인을 앞으로 옮겼다
- ③-a의 `거래_전표의_회계일은_현재_영업일이다`(AccountServiceTest)는 이제 기본값 없이 Java가 넣은 값만 보므로 회귀 테스트로 의미가 생겼다

## 검증

- `./gradlew check` 종료 코드 0, 테스트 489개 통과
- 서브 에이전트 리뷰(읽기 전용)
  - MUST FIX: 없음
  - SHOULD IMPROVE: 기본값을 지운 이유가 V18과 테스트 주석에 겹친다 → 테스트 주석 삭제
  - ALTERNATIVE: NOT NULL 거부를 SQLState `23502`까지 단언(지금도 INSERT 문에 없는 컬럼 이름이 메시지에만 나와 충분하다). 테스트 INSERT 값을 `CURRENT_DATE` 대신 `business_day` 값으로
  - DEFER: 테스트 DB 세션이 UTC라 `CURRENT_DATE`는 영업일이 아닐 수 있고 `posted_at`과도 안 맞는다(예: `AccountServiceTest.insertTransfer`). 지금 운영 코드에 회계일로 거르는 조회가 없어 가려지는 버그는 없다 → 회계일 기준 마감(11c)에서 명시 날짜로
  - KEEP: DROP 순서와 `CASCADE` 미사용, 함수에 의존하는 다른 객체 없음, 회계일 없이 넣는 운영 경로 없음(`docs/experiments/07-index-seed.sql`은 V1~V7 전용 실험 스크립트), 기계적 INSERT 수정의 컬럼·값 위치, 함수 삭제는 가상 방어가 아님(남기면 잠그지 않고 읽는 경로가 남는다)
- 코드 파일 9개(마이그레이션 1, 테스트 8). NOT NULL 때문에 V18과 테스트 수정을 나눌 수 없다. 테스트 8개 중 7개는 컬럼 하나를 더하는 기계적 수정이다

## 바뀐 파일

- `src/main/resources/db/migration/V18__drop_accounting_date_default.sql` (새 파일)
- 테스트 8개(위 표)
- `docs/changes/11b-business-day-4.md`, `ROADMAP.md`

## 남은 작업

- ④ 영업일 전환 작업(자정 KST·앱 시작, 멱등, 재시도), 12월 휴일 누락 경고

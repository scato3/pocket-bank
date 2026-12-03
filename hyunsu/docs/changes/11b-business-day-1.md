# 레슨 11b · ① 영업일 달력과 회계일 (DB)

- 범위: 휴일 테이블, 현재 영업일 행, 전표의 회계일 컬럼. 엔티티 매핑·영업일 전환 작업은 다음 묶음
- 상태: 커밋 전
- 사용자 결정
  - 회계일은 "현재 영업일" 한 행에서 받고, 자정(00:00 KST) 전환 작업이 다음 영업일로 넘긴다
  - 휴일은 마이그레이션으로 넣는다. 2026-12-25와 2027년 평일 휴일 15건, 모두 16건(근거: 우주항공청 2027년 월력요항, 2026-06-29 발표, 확인일 2026-12-04). 노동절 대체(5/3)·제헌절 대체(7/19) 포함, 현충일(2027-06-06 일요일)은 대체공휴일 대상이 아니라 6/7은 넣지 않는다
  - 주말은 요일로 판단한다. 다음 해 휴일·임시공휴일·법령 변경은 새 마이그레이션으로 반영한다
  - 현재 영업일 초기값은 마이그레이션 실행일(KST)을 포함한 첫 영업일
  - 기존 전표 회계일은 거래 시각의 한국 날짜로 소급한다(아래 소급 정책)
  - 트리거 끄기는 마이그레이션 안에서만, 반드시 다시 켠다. 앱 계정에는 트리거 우회 권한을 주지 않는다

---

## 무엇을 막나

| 상황 | 없을 때 | 지금(DB) |
|---|---|---|
| 토요일 밤 입금 | 전표에 `posted_at`만 있어 "토요일 거래"로 집계된다 | 전표가 그 순간의 현재 영업일(전환 작업이 생기면 월요일)을 회계일로 받는다 |
| 누군가 회계일을 고침 | — | 원장 추가 전용 트리거(V10)가 막는다. `to_jsonb` 비교라 새 컬럼도 자동으로 보호된다 |

## 운영 코드 diff

`V16__create_business_calendar.sql`은 새 파일이다.

```diff
diff --git a/hyunsu/src/main/resources/db/migration/V16__create_business_calendar.sql b/hyunsu/src/main/resources/db/migration/V16__create_business_calendar.sql
new file mode 100644
index 0000000..7d54fe5
--- /dev/null
+++ b/hyunsu/src/main/resources/db/migration/V16__create_business_calendar.sql
@@ -0,0 +1,66 @@
+-- 영업일 달력과 전표의 회계일(어느 영업일 장부에 들어가는가)
+
+-- 평일 휴일만 넣는다. 주말은 요일로 판단한다
+-- 대체공휴일은 규칙으로 계산하지 않고 정부 월력요항이 확정한 날짜를 그대로 넣는다(법 개정으로 규칙이 바뀐다)
+-- 다음 해 휴일·임시공휴일은 새 마이그레이션으로 더한다. 빠뜨리면 그날 거래가 그날 회계일로 들어간다
+CREATE TABLE holidays (
+    holiday_date DATE PRIMARY KEY,
+    name         VARCHAR(50) NOT NULL
+);
+
+-- 2027년은 우주항공청 2027년 월력요항(2026-06-29 발표) 기준
+INSERT INTO holidays (holiday_date, name) VALUES
+    ('2026-12-25', '성탄절'),
+    ('2027-01-01', '신정'),
+    ('2027-02-08', '설날 연휴'),
+    ('2027-02-09', '설날 대체공휴일'),
+    ('2027-03-01', '삼일절'),
+    ('2027-05-03', '노동절 대체공휴일'),
+    ('2027-05-05', '어린이날'),
+    ('2027-05-13', '부처님오신날'),
+    ('2027-07-19', '제헌절 대체공휴일'),
+    ('2027-08-16', '광복절 대체공휴일'),
+    ('2027-09-14', '추석 연휴'),
+    ('2027-09-15', '추석'),
+    ('2027-09-16', '추석 연휴'),
+    ('2027-10-04', '개천절 대체공휴일'),
+    ('2027-10-11', '한글날 대체공휴일'),
+    ('2027-12-27', '성탄절 대체공휴일');
+
+-- 현재 영업일. 거래는 이 값을 회계일로 받고, 영업일 전환 작업만 바꾼다
+CREATE TABLE business_day (
+    id            BOOLEAN PRIMARY KEY DEFAULT TRUE,
+    business_date DATE NOT NULL,
+    -- 행이 둘이면 어느 쪽이 현재 영업일인지 정할 수 없다
+    CONSTRAINT ck_business_day_single_row CHECK (id)
+);
+
+-- 실행한 날(KST)을 포함해 첫 영업일로 시작한다
+INSERT INTO business_day (business_date)
+SELECT MIN(d)
+  FROM (SELECT (now() AT TIME ZONE 'Asia/Seoul')::DATE + i AS d FROM generate_series(0, 30) AS i) AS days
+ WHERE EXTRACT(ISODOW FROM d) < 6
+   AND d NOT IN (SELECT holiday_date FROM holidays);
+
+CREATE FUNCTION current_business_date() RETURNS DATE AS $$
+    SELECT business_date FROM business_day
+$$ LANGUAGE sql STABLE;
+
+-- 회계일. 새 전표는 넣는 순간의 현재 영업일을 기본값으로 받는다(앱이 넣지 않아도, SQL 로 넣어도)
+ALTER TABLE journal_entries
+    ADD COLUMN accounting_date DATE;
+
+-- 기존 전표는 거래 시각의 한국 날짜로 소급한다. 주말·휴일 거래에도 그 날짜가 들어간다(영업일로 옮기지 않는다)
+-- 원장 추가 전용 트리거(V10)가 UPDATE 를 막아 이 문장 동안만 끄고 바로 켠다
+-- 마이그레이션은 한 트랜잭션이라 중간에 실패하면 트리거를 끈 것도 함께 되돌아간다
+ALTER TABLE journal_entries DISABLE TRIGGER journal_entries_append_only;
+UPDATE journal_entries SET accounting_date = (posted_at AT TIME ZONE 'Asia/Seoul')::DATE;
+ALTER TABLE journal_entries ENABLE TRIGGER journal_entries_append_only;
+
+ALTER TABLE journal_entries
+    ALTER COLUMN accounting_date SET DEFAULT current_business_date();
+ALTER TABLE journal_entries
+    ALTER COLUMN accounting_date SET NOT NULL;
+
+-- 앱 계정: 읽기만. 회계일 기본값 함수가 앱 계정 권한으로 business_day 를 읽는다. 트리거를 끌 권한은 주지 않는다
+GRANT SELECT ON holidays, business_day TO pocketbank_app;
```

- **회계일 기본값 `current_business_date()`**: 이번 묶음에서는 앱 코드를 바꾸지 않으려고 DB 기본값으로 채운다. `NOT NULL`만 더하면 지금 앱은 회계일 없이 전표를 넣어 모든 거래가 실패한다
- **소급 정책**: 기존 전표는 거래 시각(`posted_at`)의 한국 날짜를 회계일로 받는다. 주말·휴일에 들어온 기존 전표에도 그 주말·휴일 날짜가 들어간다. 영업일로 옮기지 않는다. 영업일 규칙은 이 마이그레이션 뒤에 들어온 전표부터 적용된다
- **트리거 끄기**: 원장 추가 전용 트리거가 UPDATE를 막아 소급 UPDATE 한 문장 동안만 끄고 바로 켠다. Flyway는 마이그레이션을 한 트랜잭션으로 돌려, 실패하면 트리거를 끈 것도 함께 되돌아간다. ADD COLUMN이 잡은 배타 잠금이 커밋까지 유지돼 그동안 다른 세션은 전표를 넣을 수 없다
- **대체공휴일**: 규칙으로 계산하지 않고 정부가 확정한 날짜를 행으로 넣는다. 규칙(설·추석은 일요일과 겹칠 때, 삼일절·어린이날·부처님오신날·광복절·개천절·한글날·성탄절은 토·일과 겹칠 때, 현충일·신정은 대상 아님)은 법 개정으로 바뀌고 음력 계산도 필요하다
- **권한**: 앱 계정은 휴일·현재 영업일을 읽기만 한다. 전환 작업이 쓸 권한은 그 묶음에서 방식과 함께 정한다

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `BusinessCalendarTableTest`(새 파일) | 휴일 16건. 현재 영업일은 주말·휴일이 아니고 실행일(KST)부터 그 전날까지 영업일이 없다(= 실행일을 포함한 첫 영업일). 두 번째 행 거부. 새 전표 회계일 = 현재 영업일(과거 날짜 2000-01-04로 바꿔 확인). 회계일 UPDATE는 원장 추가 전용 트리거가 거부(= 트리거가 다시 켜졌다). 앱 계정은 읽기만 |

## 재현 → 수정

| 테스트 | 수정 전 | 수정 후 |
|---|---|---|
| `BusinessCalendarTableTest` 6개 | 6개 실패(테이블·컬럼 없음, `BadSqlGrammarException`) | 통과 |

**소급 수동 검증**: 테스트 DB는 V16 시점에 전표가 0건이라 소급 UPDATE를 자동 테스트로 볼 수 없다. 임시 PostgreSQL 18 컨테이너에 V1~V15를 적용하고 전표 2건을 넣은 뒤 V16을 적용했다(확인 후 컨테이너 삭제).

| 전표 `posted_at`(UTC) | 회계일 |
|---|---|
| 2026-11-28 14:00 (KST 토 23:00) | 2026-11-28(토). 소급 정책대로 주말 날짜 |
| 2026-12-03 15:30 (KST 금 00:30) | 2026-12-04(금) |

트리거 `journal_entries_append_only`는 `tgenabled = O`(켜짐), 현재 영업일은 실행일 2026-12-04(금) 당일이었다. 이 검증은 리뷰 반영 전 버전으로 했고, 그 뒤 바뀐 부분은 초기 영업일 계산식(날짜 연산만으로)과 권한이며 둘 다 자동 테스트가 본다.

## 검증

- `./gradlew check` 종료 코드 0, 테스트 484개 통과
- 서브 에이전트 리뷰(읽기 전용)
  - MUST FIX: 없음
  - SHOULD IMPROVE(모두 반영)
    - 앱 계정의 `UPDATE (business_date)` 권한을 쓰는 코드가 없는데 미리 줬다. 적용한 마이그레이션은 못 고치므로 전환 작업 설계를 미리 정하는 셈 → 뺐다
    - 테스트 날짜 2027-02-10은 그날 실행하면 실제 영업일과 같아 거짓 통과한다 → 2000-01-04
    - "주말·휴일이 아니다"만 보면 한 달 뒤 영업일이어도 통과한다 → 실행일부터 전날까지 영업일이 없다는 단언 추가
    - `generate_series(date, date, interval)`은 timestamp를 거친다 → 정수 오프셋으로 날짜 연산만
  - ALTERNATIVE
    - DB 기본값 vs Java에서 넣기: 기본값은 앱이 값을 직접 넣으면 무시되고, 엔티티에 그냥 매핑하면 Hibernate가 NULL을 넣어 기본값이 꺼진다. V12(`public_id`)는 "기본값은 SQL용, 앱은 Java에서" 원칙이었다 → 전환 작업 묶음에서 다시 정한다
    - 함수 본문 `BEGIN ATOMIC`(만들 때 이름 확정·의존성 기록), `ALTER COLUMN … TYPE … USING`으로 트리거 없이 소급(드러나지 않는 우회라 채택 안 함)
  - DEFER
    - **자정 전환 경계**: 기본값은 INSERT 순간 영업일을 잠금 없이 읽는다. 23:59:59에 D를 읽은 거래가 전환 커밋 뒤에 커밋되면 D일 마감에서 빠진다. 전표를 넣는 쪽이 `FOR SHARE`로 읽어 전환을 기다리게 하는 방법 등 → ② 설계 결정
    - 큰 테이블이면 소급 UPDATE·`SET NOT NULL` 동안 전표 쓰기가 모두 멈춘다(나눠 소급, `CHECK … NOT VALID` → `VALIDATE`)
    - `accounting_date` 인덱스는 회계일별 조회가 생길 때
  - KEEP: 트리거 끄기·켜기와 트랜잭션, V10 비교와 맞물림(취소는 통과·회계일 변경은 거부, 역분개는 취소한 날 영업일), 소급 → 기본값 → NOT NULL 순서, 행 하나 테이블 관용구, 30일 안에 영업일이 없으면 NOT NULL로 크게 실패(방어 코드 불필요), 함수 `STABLE`·`SECURITY INVOKER`

## 바뀐 파일

- `src/main/resources/db/migration/V16__create_business_calendar.sql` (새 파일)
- `src/test/java/com/pocketbank/account/BusinessCalendarTableTest.java` (새 파일)
- `docs/changes/11b-business-day-1.md`, `ROADMAP.md`

## 남은 작업

- ② 영업일 전환 작업(자정 KST)과 회계일을 넣는 방식(DB 기본값 유지 vs Java), 자정 경계 잠금
- 엔티티에 회계일 매핑
- 운영 메모: 매년 월력요항 발표(6월경) 뒤 다음 해 휴일 마이그레이션, 임시공휴일은 지정될 때마다 마이그레이션

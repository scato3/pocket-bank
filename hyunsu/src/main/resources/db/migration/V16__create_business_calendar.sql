-- 영업일 달력과 전표의 회계일(어느 영업일 장부에 들어가는가)

-- 평일 휴일만 넣는다. 주말은 요일로 판단한다
-- 대체공휴일은 규칙으로 계산하지 않고 정부 월력요항이 확정한 날짜를 그대로 넣는다(법 개정으로 규칙이 바뀐다)
-- 다음 해 휴일·임시공휴일은 새 마이그레이션으로 더한다. 빠뜨리면 그날 거래가 그날 회계일로 들어간다
CREATE TABLE holidays (
    holiday_date DATE PRIMARY KEY,
    name         VARCHAR(50) NOT NULL
);

-- 2027년은 우주항공청 2027년 월력요항(2026-06-29 발표) 기준
INSERT INTO holidays (holiday_date, name) VALUES
    ('2026-12-25', '성탄절'),
    ('2027-01-01', '신정'),
    ('2027-02-08', '설날 연휴'),
    ('2027-02-09', '설날 대체공휴일'),
    ('2027-03-01', '삼일절'),
    ('2027-05-03', '노동절 대체공휴일'),
    ('2027-05-05', '어린이날'),
    ('2027-05-13', '부처님오신날'),
    ('2027-07-19', '제헌절 대체공휴일'),
    ('2027-08-16', '광복절 대체공휴일'),
    ('2027-09-14', '추석 연휴'),
    ('2027-09-15', '추석'),
    ('2027-09-16', '추석 연휴'),
    ('2027-10-04', '개천절 대체공휴일'),
    ('2027-10-11', '한글날 대체공휴일'),
    ('2027-12-27', '성탄절 대체공휴일');

-- 현재 영업일. 거래는 이 값을 회계일로 받고, 영업일 전환 작업만 바꾼다
CREATE TABLE business_day (
    id            BOOLEAN PRIMARY KEY DEFAULT TRUE,
    business_date DATE NOT NULL,
    -- 행이 둘이면 어느 쪽이 현재 영업일인지 정할 수 없다
    CONSTRAINT ck_business_day_single_row CHECK (id)
);

-- 실행한 날(KST)을 포함해 첫 영업일로 시작한다
INSERT INTO business_day (business_date)
SELECT MIN(d)
  FROM (SELECT (now() AT TIME ZONE 'Asia/Seoul')::DATE + i AS d FROM generate_series(0, 30) AS i) AS days
 WHERE EXTRACT(ISODOW FROM d) < 6
   AND d NOT IN (SELECT holiday_date FROM holidays);

CREATE FUNCTION current_business_date() RETURNS DATE AS $$
    SELECT business_date FROM business_day
$$ LANGUAGE sql STABLE;

-- 회계일. 새 전표는 넣는 순간의 현재 영업일을 기본값으로 받는다(앱이 넣지 않아도, SQL 로 넣어도)
ALTER TABLE journal_entries
    ADD COLUMN accounting_date DATE;

-- 기존 전표는 거래 시각의 한국 날짜로 소급한다. 주말·휴일 거래에도 그 날짜가 들어간다(영업일로 옮기지 않는다)
-- 원장 추가 전용 트리거(V10)가 UPDATE 를 막아 이 문장 동안만 끄고 바로 켠다
-- 마이그레이션은 한 트랜잭션이라 중간에 실패하면 트리거를 끈 것도 함께 되돌아간다
ALTER TABLE journal_entries DISABLE TRIGGER journal_entries_append_only;
UPDATE journal_entries SET accounting_date = (posted_at AT TIME ZONE 'Asia/Seoul')::DATE;
ALTER TABLE journal_entries ENABLE TRIGGER journal_entries_append_only;

ALTER TABLE journal_entries
    ALTER COLUMN accounting_date SET DEFAULT current_business_date();
ALTER TABLE journal_entries
    ALTER COLUMN accounting_date SET NOT NULL;

-- 앱 계정: 읽기만. 회계일 기본값 함수가 앱 계정 권한으로 business_day 를 읽는다. 트리거를 끌 권한은 주지 않는다
GRANT SELECT ON holidays, business_day TO pocketbank_app;

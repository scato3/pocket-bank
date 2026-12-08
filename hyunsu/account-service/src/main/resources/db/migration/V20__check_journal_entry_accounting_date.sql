-- 전표의 회계일은 현재 영업일이어야 한다. 지난 영업일은 마감됐거나 마감 중이라 전표를 더하면 마감 집계가 틀어진다
-- 보정은 현재 영업일의 새 전표(역분개 등)로 한다. 앱 밖에서 넣는 SQL 도 같다
-- 현재 영업일을 FOR SHARE 로 읽어 영업일 전환(테이블 EXCLUSIVE 잠금)과 엇갈리지 않는다
-- 현재 영업일 행이 없으면 STRICT 가 실패시킨다. STRICT 가 없으면 값이 NULL 이라 비교도 NULL 이 되어 그냥 통과한다
-- 회계일이 비었으면 NOT NULL 이 거부하도록 넘긴다(제약 검사는 BEFORE 트리거 뒤에 돈다)
CREATE FUNCTION check_journal_entry_accounting_date() RETURNS TRIGGER AS $$
DECLARE
    v_business_date DATE;
BEGIN
    SELECT business_date INTO STRICT v_business_date FROM business_day FOR SHARE;
    IF NEW.accounting_date <> v_business_date THEN
        RAISE EXCEPTION 'ck_journal_entry_accounting_date: accounting date % is not the current business date %',
            NEW.accounting_date, v_business_date
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER ck_journal_entry_accounting_date
    BEFORE INSERT ON journal_entries
    FOR EACH ROW EXECUTE FUNCTION check_journal_entry_accounting_date();

-- 줄도 같은 규칙이다. 차대가 맞는 줄 한 쌍은 V4 차대 검사를 지나, 지난 회계일 전표에 더하면 마감 집계가 틀어진다
-- 전표가 없으면 외래 키가 거부하도록 넘긴다
CREATE FUNCTION check_journal_line_accounting_date() RETURNS TRIGGER AS $$
DECLARE
    v_business_date DATE;
BEGIN
    SELECT business_date INTO STRICT v_business_date FROM business_day FOR SHARE;
    IF EXISTS (SELECT 1 FROM journal_entries
               WHERE id = NEW.journal_entry_id AND accounting_date <> v_business_date) THEN
        RAISE EXCEPTION 'ck_journal_line_accounting_date: journal entry % is not on the current business date %',
            NEW.journal_entry_id, v_business_date
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER ck_journal_line_accounting_date
    BEFORE INSERT ON journal_lines
    FOR EACH ROW EXECUTE FUNCTION check_journal_line_accounting_date();

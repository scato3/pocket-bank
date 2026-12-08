-- 전표마다 차변 합계 = 대변 합계를 DB 가 지킨다. 앱 검증(레슨 3a ③)과 별개로, 앱 버그·수동 SQL 실수를 막는 마지막 방어선이다
-- 여러 줄에 걸친 규칙이라 행 단위 CHECK 로는 못 막는다. 그래서 트리거로 전표 전체를 다시 계산한다
-- 헤더와 줄은 서로 다른 문장으로 들어와서 중간에는 항상 어긋나 있다. 그래서 커밋 직전에 검사한다(DEFERRABLE INITIALLY DEFERRED)
-- 막지 못하는 것: TRUNCATE(행 트리거가 돌지 않는다), 테이블 소유자의 DISABLE TRIGGER. 실수가 아닌 의도적 우회는 권한으로 막는다

CREATE FUNCTION check_journal_entry_balanced(p_entry_id BIGINT) RETURNS VOID AS $$
DECLARE
    v_line_count BIGINT;
    v_debit NUMERIC;
    v_credit NUMERIC;
BEGIN
    -- 같은 트랜잭션에서 전표까지 지웠으면 검사할 전표가 없다
    IF NOT EXISTS (SELECT 1 FROM journal_entries WHERE id = p_entry_id) THEN
        RETURN;
    END IF;

    SELECT COUNT(*),
           COALESCE(SUM(amount) FILTER (WHERE side = 'DEBIT'), 0),
           COALESCE(SUM(amount) FILTER (WHERE side = 'CREDIT'), 0)
      INTO v_line_count, v_debit, v_credit
      FROM journal_lines
     WHERE journal_entry_id = p_entry_id;

    -- 줄이 없으면 차변·대변이 둘 다 0 이라 합계 비교만으로는 통과한다
    IF v_line_count = 0 OR v_debit <> v_credit THEN
        RAISE EXCEPTION 'ck_journal_entry_balanced: journal entry % is not balanced (lines %, debit %, credit %)',
            p_entry_id, v_line_count, v_debit, v_credit
            USING ERRCODE = 'check_violation';
    END IF;
END;
$$ LANGUAGE plpgsql;

CREATE FUNCTION check_journal_entry_balanced_trigger() RETURNS TRIGGER AS $$
BEGIN
    IF TG_TABLE_NAME = 'journal_entries' THEN
        PERFORM check_journal_entry_balanced(NEW.id);
    ELSE
        -- 줄의 전표를 바꾸는 UPDATE 는 옮겨 간 전표와 남은 전표를 둘 다 본다
        IF TG_OP IN ('UPDATE', 'DELETE') THEN
            PERFORM check_journal_entry_balanced(OLD.journal_entry_id);
        END IF;
        IF TG_OP IN ('INSERT', 'UPDATE') THEN
            PERFORM check_journal_entry_balanced(NEW.journal_entry_id);
        END IF;
    END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

-- 줄 단위로 실행되어 줄이 n개인 전표는 커밋 때 n번 계산된다. 전표당 줄이 몇 개뿐이라 그대로 둔다
CREATE CONSTRAINT TRIGGER ck_journal_entry_balanced_lines
    AFTER INSERT OR UPDATE OR DELETE ON journal_lines
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION check_journal_entry_balanced_trigger();

-- 줄 없이 헤더만 넣으면 줄 트리거가 실행되지 않으므로 헤더에도 건다
CREATE CONSTRAINT TRIGGER ck_journal_entry_balanced_entries
    AFTER INSERT ON journal_entries
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION check_journal_entry_balanced_trigger();

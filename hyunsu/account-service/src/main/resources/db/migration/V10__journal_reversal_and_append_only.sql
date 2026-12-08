-- 거래 취소(역분개)와 원장 추가 전용(append-only). 레슨 8a 사용자 결정: 역분개 전표 + 원전표 상태 컬럼, 트리거와 계정 권한 둘 다
-- 적용된 V3·V4·V7 은 고치지 않는다(Flyway 체크섬이 바뀌어 기존 DB 에서 앱이 시작되지 않는다)

-- 원전표 상태. 취소되면 REVERSED 로 바뀐다. 원장에서 허용하는 유일한 UPDATE 다(아래 트리거)
ALTER TABLE journal_entries
    ADD COLUMN status VARCHAR(20) NOT NULL DEFAULT 'POSTED';
ALTER TABLE journal_entries
    ADD CONSTRAINT ck_journal_entries_status CHECK (status IN ('POSTED', 'REVERSED'));

-- 역분개 전표가 뒤집은 원전표. UNIQUE 라 한 거래는 한 번만 취소된다(동시 취소 2건이 와도 하나는 여기서 막힌다)
ALTER TABLE journal_entries
    ADD COLUMN reversal_of BIGINT;
ALTER TABLE journal_entries
    ADD CONSTRAINT fk_journal_entries_reversal_of FOREIGN KEY (reversal_of) REFERENCES journal_entries (id);
ALTER TABLE journal_entries
    ADD CONSTRAINT uq_journal_entries_reversal_of UNIQUE (reversal_of);

ALTER TABLE journal_entries DROP CONSTRAINT ck_journal_entries_entry_type;
ALTER TABLE journal_entries
    ADD CONSTRAINT ck_journal_entries_entry_type
        CHECK (entry_type IN ('DEPOSIT', 'WITHDRAWAL', 'TRANSFER', 'REVERSAL'));
-- 역분개 전표만 원전표를 가리키고, 역분개 전표는 반드시 가리킨다
ALTER TABLE journal_entries
    ADD CONSTRAINT ck_journal_entries_reversal_of CHECK ((entry_type = 'REVERSAL') = (reversal_of IS NOT NULL));
-- 역분개를 다시 취소하지 않는다. 잘못 취소했으면 원거래를 새로 한다
ALTER TABLE journal_entries
    ADD CONSTRAINT ck_journal_entries_reversal_not_reversed CHECK (entry_type <> 'REVERSAL' OR status = 'POSTED');

-- 원장은 추가만 한다. V4 차대 트리거는 고친 뒤의 차대만 다시 볼 뿐이라, 차대가 맞는 수정·삭제는 막지 못했다
-- 전표에서 허용하는 변경은 상태 POSTED → REVERSED 하나뿐이고, 다른 컬럼은 그대로여야 한다
-- 함정: superuser 는 session_replication_role = replica 로 트리거를 끌 수 있다. 테스트 정리만 그렇게 지우고(TestAccounts),
-- 운영 앱 계정은 superuser 가 아니어야 하며 원장 권한도 SELECT·INSERT(전표는 status UPDATE)로 좁힌다(레슨 8a ②)
CREATE FUNCTION reject_journal_change() RETURNS TRIGGER AS $$
BEGIN
    -- IF 를 둘로 나눈다. 한 조건에 함께 쓰자 journal_lines 의 UPDATE·DELETE 가 append-only 오류가 아니라
    -- BadSqlGrammarException 으로 실패했다(확인: 테스트). journal_lines 에 없는 OLD.status 를 조건에서 찾다 실패한 것으로 본다
    IF TG_TABLE_NAME = 'journal_entries' AND TG_OP = 'UPDATE' THEN
        -- status 를 뺀 나머지 컬럼이 모두 같아야 한다. 컬럼을 하나씩 비교하면 나중에 더한 컬럼은 고칠 수 있게 남는다
        IF OLD.status = 'POSTED' AND NEW.status = 'REVERSED'
            AND to_jsonb(NEW) - 'status' = to_jsonb(OLD) - 'status' THEN
            RETURN NEW;
        END IF;
    END IF;
    RAISE EXCEPTION 'journal_append_only: % on % is not allowed', TG_OP, TG_TABLE_NAME
        USING ERRCODE = 'restrict_violation';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER journal_lines_append_only
    BEFORE UPDATE OR DELETE ON journal_lines
    FOR EACH ROW EXECUTE FUNCTION reject_journal_change();

CREATE TRIGGER journal_entries_append_only
    BEFORE UPDATE OR DELETE ON journal_entries
    FOR EACH ROW EXECUTE FUNCTION reject_journal_change();

-- TRUNCATE 는 행 트리거가 돌지 않아 따로 막는다
CREATE TRIGGER journal_lines_no_truncate
    BEFORE TRUNCATE ON journal_lines
    FOR EACH STATEMENT EXECUTE FUNCTION reject_journal_change();

CREATE TRIGGER journal_entries_no_truncate
    BEFORE TRUNCATE ON journal_entries
    FOR EACH STATEMENT EXECUTE FUNCTION reject_journal_change();

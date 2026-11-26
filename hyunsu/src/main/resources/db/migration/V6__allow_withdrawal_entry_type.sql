-- 출금 전표(레슨 4). 이미 적용된 V3 는 고치지 않는다(Flyway 체크섬이 바뀌어 기존 DB 에서 앱이 시작되지 않는다)
ALTER TABLE journal_entries DROP CONSTRAINT ck_journal_entries_entry_type;

ALTER TABLE journal_entries
    ADD CONSTRAINT ck_journal_entries_entry_type CHECK (entry_type IN ('DEPOSIT', 'WITHDRAWAL'));

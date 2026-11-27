-- 이체 전표(레슨 6). 적용된 V6 는 고치지 않는다(이유는 V6 와 같다)
ALTER TABLE journal_entries DROP CONSTRAINT ck_journal_entries_entry_type;

ALTER TABLE journal_entries
    ADD CONSTRAINT ck_journal_entries_entry_type CHECK (entry_type IN ('DEPOSIT', 'WITHDRAWAL', 'TRANSFER'));

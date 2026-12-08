-- 원장 규칙(차대, 추가 전용, 회계일 = 현재 영업일)은 엔티티·서비스가 지킨다. DB 에는 선언형 제약과 앱 계정 권한만 둔다
-- 앱 계정은 원장 DELETE·TRUNCATE 권한이 없고 전표는 status 만 UPDATE 할 수 있다(V11)
DROP TRIGGER ck_journal_entry_balanced_lines ON journal_lines;
DROP TRIGGER ck_journal_entry_balanced_entries ON journal_entries;
DROP FUNCTION check_journal_entry_balanced_trigger();
DROP FUNCTION check_journal_entry_balanced(BIGINT);

DROP TRIGGER journal_lines_append_only ON journal_lines;
DROP TRIGGER journal_entries_append_only ON journal_entries;
DROP TRIGGER journal_lines_no_truncate ON journal_lines;
DROP TRIGGER journal_entries_no_truncate ON journal_entries;
DROP FUNCTION reject_journal_change();

DROP TRIGGER ck_journal_entry_accounting_date ON journal_entries;
DROP TRIGGER ck_journal_line_accounting_date ON journal_lines;
DROP FUNCTION check_journal_entry_accounting_date();
DROP FUNCTION check_journal_line_accounting_date();

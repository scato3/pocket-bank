-- 일 마감·매일 대사가 회계일로 전표를 고른다. 없으면 하루치를 보려고 쌓인 전표 전체를 훑는다
-- 트랜잭션 밖에서 돈다(V32__…sql.conf). CONCURRENTLY 를 쓰는 이유와 실패 뒤 처리는 V31 과 같다
CREATE INDEX CONCURRENTLY ix_journal_entries_accounting_date ON journal_entries (accounting_date);

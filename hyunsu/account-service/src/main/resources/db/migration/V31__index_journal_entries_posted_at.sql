-- 거래 이벤트 누락 대사가 posted_at 구간으로 전표를 고른다
-- 함정: CONCURRENTLY 없이 만들면 다 만들 때까지 전표 INSERT(모든 입출금)가 막힌다. CONCURRENTLY 는 트랜잭션 안에서 못 돌아
-- 이 파일만 트랜잭션 밖에서 돈다(V31__…sql.conf). 실패하면 INVALID 인덱스가 남아 지우고 다시 돌려야 한다
CREATE INDEX CONCURRENTLY ix_journal_entries_posted_at ON journal_entries (posted_at);

-- 회계일은 거래가 현재 영업일을 공유 잠금으로 읽어 넣는다. 기본값은 잠금 없이 읽어 자정 전환과 엇갈리고,
-- 값을 빠뜨린 코드·수동 SQL 을 조용히 채운다. 지우면 빠뜨린 INSERT 는 NOT NULL 로 바로 실패한다
ALTER TABLE journal_entries
    ALTER COLUMN accounting_date DROP DEFAULT;

DROP FUNCTION current_business_date();

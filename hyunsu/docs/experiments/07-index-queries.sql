-- 레슨 7 ② 조회 측정. QueryDSL 이 만든 SQL 과 바인딩 타입 그대로(확인: Hibernate bind 로그)
--   첫 쪽:   (account_id BIGINT, ledger_account VARCHAR, limit INTEGER)
--   다음 쪽: (account_id BIGINT, ledger_account VARCHAR, cursor BIGINT, limit INTEGER)
-- 쪽 크기 20 이라 limit 은 21. 변수: :acct 계좌 id, :cursor 깊은 쪽 커서, :mode force_custom_plan | force_generic_plan | auto
-- 조회 측정만 담았다. 후보 인덱스 DDL, 크기·INSERT 비용, auto 7번 실행, 외래 키·대사·OFFSET 비교는 레슨 문서 2-4 에 쿼리와 함께 적었다

PREPARE first_page(BIGINT, VARCHAR, INTEGER) AS
SELECT jle1_0.id, je1_0.entry_type, jle1_0.side, jle1_0.amount, je1_0.posted_at
  FROM journal_lines jle1_0
  JOIN journal_entries je1_0 ON je1_0.id = jle1_0.journal_entry_id
 WHERE jle1_0.account_id = $1 AND jle1_0.ledger_account = $2
 ORDER BY jle1_0.id DESC
 FETCH FIRST $3 ROWS ONLY;

PREPARE next_page(BIGINT, VARCHAR, BIGINT, INTEGER) AS
SELECT jle1_0.id, je1_0.entry_type, jle1_0.side, jle1_0.amount, je1_0.posted_at
  FROM journal_lines jle1_0
  JOIN journal_entries je1_0 ON je1_0.id = jle1_0.journal_entry_id
 WHERE jle1_0.account_id = $1 AND jle1_0.ledger_account = $2 AND jle1_0.id < $3
 ORDER BY jle1_0.id DESC
 FETCH FIRST $4 ROWS ONLY;

SET plan_cache_mode = :mode;

-- 한 번 돌려 캐시를 데운 뒤 측정한다(결과는 버린다)
\o /dev/null
EXECUTE first_page(:acct, 'CUSTOMER_DEPOSIT', 21);
EXECUTE next_page(:acct, 'CUSTOMER_DEPOSIT', :cursor, 21);
\o
\echo '### first_page'
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF) EXECUTE first_page(:acct, 'CUSTOMER_DEPOSIT', 21);

\echo '### next_page'
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF) EXECUTE next_page(:acct, 'CUSTOMER_DEPOSIT', :cursor, 21);

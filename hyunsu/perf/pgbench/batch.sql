-- 대사 작업의 세 쿼리(ReconciliationJob). 상한 없이 끝까지 돌린다
SET statement_timeout = 0;
\timing on
SELECT count(*) FROM (SELECT e.id FROM journal_entries e LEFT JOIN journal_lines l ON l.journal_entry_id = e.id GROUP BY e.id HAVING COUNT(l.id) = 0 OR COALESCE(SUM(l.amount) FILTER (WHERE l.side = 'DEBIT'), 0) <> COALESCE(SUM(l.amount) FILTER (WHERE l.side = 'CREDIT'), 0)) x;
SELECT count(*) FROM (SELECT a.id FROM accounts a LEFT JOIN journal_lines l ON l.account_id = a.id AND l.ledger_account = 'CUSTOMER_DEPOSIT' LEFT JOIN ledger_accounts la ON la.code = l.ledger_account GROUP BY a.id HAVING a.balance <> COALESCE(SUM(CASE WHEN l.side = la.normal_side THEN l.amount WHEN l.side IS NOT NULL THEN -l.amount END), 0)) x;
SELECT la.code, t.debit = t.credit FROM ledger_accounts la CROSS JOIN LATERAL (SELECT COALESCE(SUM(l.amount) FILTER (WHERE l.side = 'DEBIT'), 0) AS debit, COALESCE(SUM(l.amount) FILTER (WHERE l.side = 'CREDIT'), 0) AS credit FROM journal_lines l WHERE l.ledger_account = la.code) t;

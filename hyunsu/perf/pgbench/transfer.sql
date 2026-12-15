-- 당행 이체 한 건: 두 계좌를 id 순서로 잠그고, 한도 집계, 전표·원장 두 줄, 잔액 두 개
\set a random(2, 100000)
\set b random(2, 100000)
BEGIN;
SELECT id FROM accounts WHERE id IN (:a, :b) ORDER BY id FOR NO KEY UPDATE;
SELECT COALESCE(SUM(l.amount), 0) FROM journal_lines l JOIN journal_entries e ON e.id = l.journal_entry_id
 WHERE l.account_id = :a AND l.ledger_account = 'CUSTOMER_DEPOSIT' AND l.side = 'DEBIT' AND e.entry_type = 'TRANSFER'
   AND e.status = 'POSTED'
   AND e.posted_at >= date_trunc('day', now() AT TIME ZONE 'Asia/Seoul') AT TIME ZONE 'Asia/Seoul'
   AND e.posted_at < (date_trunc('day', now() AT TIME ZONE 'Asia/Seoul') + interval '1 day') AT TIME ZONE 'Asia/Seoul';
INSERT INTO journal_entries (entry_type, posted_at, status, accounting_date)
VALUES ('TRANSFER', now(), 'POSTED', (now() AT TIME ZONE 'Asia/Seoul')::date) RETURNING id AS eid \gset
INSERT INTO journal_lines (journal_entry_id, ledger_account, account_id, side, amount)
VALUES (:eid, 'CUSTOMER_DEPOSIT', :a, 'DEBIT', 1), (:eid, 'CUSTOMER_DEPOSIT', :b, 'CREDIT', 1);
UPDATE accounts SET balance = balance - 1 WHERE id = :a;
UPDATE accounts SET balance = balance + 1 WHERE id = :b;
COMMIT;

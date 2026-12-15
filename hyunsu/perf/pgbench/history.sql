-- 거래내역 첫 쪽(앱 TransactionHistoryQuery 와 같은 SQL)
\set acc random(2, 100000)
SELECT l.id, e.public_id, e.entry_type, o.entry_type, l.side, l.amount, e.posted_at
  FROM journal_lines l JOIN journal_entries e ON e.id = l.journal_entry_id
  LEFT JOIN journal_entries o ON o.id = e.reversal_of
 WHERE l.account_id = :acc AND l.ledger_account = 'CUSTOMER_DEPOSIT'
 ORDER BY l.id DESC LIMIT 21;
